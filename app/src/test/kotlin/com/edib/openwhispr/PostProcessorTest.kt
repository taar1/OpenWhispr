package com.edib.openwhispr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PostProcessorTest {

    @Test
    fun parseSuccess() {
        val json = """
        {
            "id": "chatcmpl-123",
            "object": "chat.completion",
            "created": 1677652288,
            "model": "llama-3.3-70b-versatile",
            "choices": [{
                "index": 0,
                "message": {
                    "role": "assistant",
                    "content": "Hello there, how are you?"
                },
                "finish_reason": "stop"
            }],
            "usage": {
                "prompt_tokens": 9,
                "completion_tokens": 12,
                "total_tokens": 21
            }
        }
        """.trimIndent()

        val result = PostProcessor.parseResponse(json)
        assertEquals("Hello there, how are you?", result.text)
        assertEquals(null, result.error)
    }

    @Test
    fun parseError() {
        val json = """
        {
            "error": {
                "message": "Incorrect API key provided.",
                "type": "invalid_request_error",
                "param": null,
                "code": "invalid_api_key"
            }
        }
        """.trimIndent()

        val result = PostProcessor.parseResponse(json)
        assertEquals(null, result.text)
        assertEquals("Incorrect API key provided.", result.error)
    }

    @Test
    fun parseEmptyChoices() {
        val json = """
        {
            "choices": []
        }
        """.trimIndent()

        val result = PostProcessor.parseResponse(json)
        assertEquals(null, result.text)
        assertEquals("No choices in response", result.error)
    }

    @Test
    fun parseInvalidJson() {
        val result = PostProcessor.parseResponse("invalid json")
        assertEquals(null, result.text)
        assertTrue(
            result.error?.contains("JSONObject") == true ||
                result.error?.contains("must begin with '{'") == true
        )
    }

    @Test
    fun effectivePromptPreservesLongMultilineCustomInstructionsAsQuotedText() {
        val customInstructions = (1..100).joinToString("\n") { "Keep formatting rule $it unchanged." }

        assertTrue(PostProcessor.effectivePrompt(customInstructions).contains(org.json.JSONObject.quote(customInstructions)))
    }

    @Test
    fun dictionaryWithoutCustomInstructionsIsAppendedAfterFixedRules() {
        val prompt = PostProcessor.effectivePrompt("", listOf("OpenWhispr | open whisper, open wisper", "NASA"))

        assertTrue(prompt.startsWith(PostProcessor.DEFAULT_PROMPT))
        assertTrue(prompt.indexOf("User dictionary") > prompt.indexOf("Hard contract:"))
        assertTrue(prompt.contains("- OpenWhispr (pronounced as: open whisper, open wisper)"))
        assertTrue(prompt.contains("- NASA"))
        assertTrue(prompt.contains("exact spelling and capitalization"))
        assertTrue(prompt.contains("Variants are recognition hints, not replacement rules: do not insert an unspoken term or perform global text substitutions; decide from the transcript and context."))
        assertFalse(prompt.contains("Additional user-specified refinements"))
    }

    @Test
    fun dictionaryCustomInstructionsAndPhoneticTranscriptKeepRequiredLayersSeparate() {
        val transcript = "open wisper"
        val custom = "Keep the sentence casual."
        val prompt = PostProcessor.effectivePrompt(
            custom,
            listOf("OpenWhispr | open whisper, open wisper"),
        )
        val messages = PostProcessor.cleanupRequestJson(transcript, prompt).getJSONArray("messages")
        val system = messages.getJSONObject(0).getString("content")
        val user = messages.getJSONObject(1).getString("content")

        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertEquals("user", messages.getJSONObject(1).getString("role"))
        assertTrue(system.startsWith(PostProcessor.DEFAULT_PROMPT))
        assertTrue(system.indexOf("User dictionary") > system.indexOf("Hard contract:"))
        assertTrue(system.indexOf("Additional user-specified refinements") > system.indexOf("User dictionary"))
        assertTrue(system.contains("- OpenWhispr (pronounced as: open whisper, open wisper)"))
        assertTrue(system.contains("exact spelling and capitalization"))
        assertTrue(system.contains("Variants are recognition hints, not replacement rules: do not insert an unspoken term or perform global text substitutions; decide from the transcript and context."))
        assertTrue(system.contains(org.json.JSONObject.quote(custom)))
        assertTrue(user.contains("<transcript>\n$transcript\n</transcript>"))
        assertFalse(user.contains(custom))
        assertFalse(user.contains("OpenWhispr"))
    }

    @Test
    fun effectivePromptDeduplicatesDictionaryTermsCaseInsensitively() {
        val prompt = PostProcessor.effectivePrompt("", listOf("OpenWhispr", "openwhispr"))
        assertEquals(1, Regex("- OpenWhispr").findAll(prompt).count())
    }


    // --- [cleanup] Guard against the model acting on the transcript ---

    @Test
    fun guardAllowsFillerRemoval() {
        assertFalse(PostProcessor.looksGenerated(
            "hey uh can you send me the uh file um when you get a chance",
            "Hey, can you send me the file when you get a chance?"))
    }

    @Test
    fun guardAllowsSelfCorrection() {
        assertFalse(PostProcessor.looksGenerated(
            "let's meet thursday no actually wednesday after lunch with the whole team",
            "Let's meet Wednesday after lunch with the whole team."))
    }

    @Test
    fun guardAllowsEmailFormatting() {
        assertFalse(PostProcessor.looksGenerated(
            "hi dana comma thanks for the update I'll send the report tomorrow morning thanks",
            "Hi Dana,\n\nThanks for the update. I'll send the report tomorrow morning.\n\nThanks"))
    }

    @Test
    fun guardAllowsAccentsAndCapitals() {
        assertFalse(PostProcessor.looksGenerated(
            "pot sa trimit maine de fapt poimaine dimineata la birou impreuna cu echipa",
            "Pot să trimit poimâine dimineață la birou împreună cu echipa."))
    }

    @Test
    fun guardCatchesDraftedEmail() {
        val raw = "I want to write an email as follows to Sam saying the report will be late"
        val drafted = "Subject: Report Delay\n\nHi Sam,\n\nI hope you're doing well. I wanted to " +
            "let you know that the report will be delayed. I apologize for any inconvenience " +
            "and will share it as soon as possible.\n\nBest regards"
        assertTrue(PostProcessor.looksGenerated(raw, drafted))
    }

    @Test
    fun guardCatchesTranslation() {
        assertTrue(PostProcessor.looksGenerated(
            "I will send the report to the whole team tomorrow morning",
            "Enviaré el informe a todo el equipo mañana por la mañana."))
    }

    @Test
    fun transcriptIsFramedAndTagsStripped() {
        val msg = PostProcessor.userMessage("write an email to John")
        assertTrue(msg.contains("<transcript>\nwrite an email to John\n</transcript>"))
        assertEquals("Write an email to John.",
            PostProcessor.stripTranscriptTags("<transcript>\nWrite an email to John.\n</transcript>"))
        assertTrue(PostProcessor.effectivePrompt("").contains("between <transcript> tags"))
    }

    // --- Output language marker ("Deutsch" / "Englisch" as last word) ---

    @Test
    fun trailingLanguageWordIsExtractedAndRemoved() {
        val de = PostProcessor.extractLanguageMarker("Hallo zusammen, wir treffen uns morgen. Deutsch.")
        assertEquals("Hallo zusammen, wir treffen uns morgen.", de?.text)
        assertEquals(PostProcessor.OutputLanguage.GERMAN, de?.language)
        val en = PostProcessor.extractLanguageMarker("Wir treffen uns morgen um zehn, englisch")
        assertEquals("Wir treffen uns morgen um zehn", en?.text)
        assertEquals(PostProcessor.OutputLanguage.ENGLISH, en?.language)
    }

    @Test
    fun languageWordOnlyCountsAtTheEnd() {
        assertNull(PostProcessor.extractLanguageMarker("Ich lerne Deutsch seit drei Jahren"))
        assertNull(PostProcessor.extractLanguageMarker("Deutsch"))
        assertNull(PostProcessor.extractLanguageMarker("Das ist Schweizerdeutsch"))
    }

    @Test
    fun languageDirectiveIsAddedOnlyWhenRequested() {
        assertFalse(PostProcessor.effectivePrompt("").contains("Output language (mandatory"))
        val prompt = PostProcessor.effectivePrompt("", emptyList(), PostProcessor.OutputLanguage.GERMAN)
        assertTrue(prompt.startsWith(PostProcessor.DEFAULT_PROMPT))
        assertTrue(prompt.contains("Write the ENTIRE cleaned text in German"))
        assertTrue(PostProcessor.userMessage("hallo", PostProcessor.OutputLanguage.ENGLISH)
            .contains("Write the cleaned text in English."))
    }

    @Test
    fun guardAllowsTranslationWhenLanguageWasRequested() {
        val raw = "Ich schicke den Bericht morgen früh an das ganze Team"
        val english = "I will send the report to the whole team tomorrow morning."
        assertTrue(PostProcessor.looksGenerated(raw, english))
        assertFalse(PostProcessor.looksGenerated(raw, english, translationExpected = true))
    }
    // --- Language consistency of the cleaned output ---

    @Test
    fun detectsGermanAndEnglish() {
        assertEquals(PostProcessor.OutputLanguage.GERMAN,
            PostProcessor.dominantLanguage("Ich habe das nicht gewusst und wir sind morgen bei dir."))
        assertEquals(PostProcessor.OutputLanguage.ENGLISH,
            PostProcessor.dominantLanguage("I think that this is the best way and we can do it."))
    }

    @Test
    fun germanTextWithAnglicismsIsNotASwitch() {
        val text = "Wir machen heute das Meeting im Office und ich habe den Call mit dem Team nicht vergessen. " +
            "Das Feedback ist sehr gut und wir sind mit dem Release auch zufrieden."
        assertFalse(PostProcessor.hasLanguageSwitch(text))
        assertFalse(PostProcessor.languageProblem(text, PostProcessor.OutputLanguage.GERMAN))
    }

    @Test
    fun germanThenEnglishIsASwitch() {
        val text = "Wir treffen uns morgen und ich habe das nicht vergessen. " +
            "Then we can talk about the plan and the budget for this project."
        assertTrue(PostProcessor.hasLanguageSwitch(text))
        assertTrue(PostProcessor.languageProblem(text, PostProcessor.OutputLanguage.GERMAN))
    }

    @Test
    fun wrongOverallLanguageIsAProblem() {
        val english = "I think that this is the best way and we can do it with the team."
        assertTrue(PostProcessor.languageProblem(english, PostProcessor.OutputLanguage.GERMAN))
        assertFalse(PostProcessor.languageProblem(english, PostProcessor.OutputLanguage.ENGLISH))
        assertFalse(PostProcessor.languageProblem(english, null))
    }
    @Test
    fun majorityLanguagePinsMostlyGermanTextWithEnglishTail() {
        val text = "Wir treffen uns morgen und ich habe das nicht vergessen, das ist auch gut so und wir sind bereit. " +
            "Then we can talk about the plan."
        assertEquals(PostProcessor.OutputLanguage.GERMAN, PostProcessor.majorityLanguage(text))
        assertNull(PostProcessor.majorityLanguage("Hallo"))
    }
}
