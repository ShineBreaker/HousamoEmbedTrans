package com.quarty.housamoembedtrans.provider;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Host tests for Pi wire protocols and the OpenCode Go session header. */
public class ProviderProtocolTest {
    private static final String UA = OpenCodeSession.userAgent("9.9");

    @Test
    public void openAiChatBodyStaysOnCompletionsFields() throws Exception {
        JSONObject body = chat(ProviderWire.OPENAI, false, true, 128);
        assertEquals("demo", body.getString("model"));
        assertEquals(128, body.getInt("max_tokens"));
        assertTrue(body.getBoolean("stream"));
        assertEquals("low", body.getString("reasoning_effort"));
        assertFalse(body.has("max_output_tokens"));
        assertFalse(body.has("input"));
        assertFalse(body.has("store"));
        JSONArray messages = body.getJSONArray("messages");
        assertEquals("system", messages.getJSONObject(0).getString("role"));
        assertEquals("rules", messages.getJSONObject(0).getString("content"));
        assertEquals("user", messages.getJSONObject(1).getString("role"));
        assertEquals("scene", messages.getJSONObject(1).getString("content"));
    }

    @Test
    public void openAiChatOmitsThinkingAndMaxTokensWhenUnset() throws Exception {
        JSONObject body = ProviderWire.buildChatBody(
            ProviderWire.OPENAI, "demo", "rules", "scene",
            false, Boolean.FALSE, null, false, "low", 0
        );
        assertFalse(body.has("reasoning_effort"));
        assertFalse(body.has("max_tokens"));
        assertFalse(body.getBoolean("stream"));
    }

    @Test
    public void responsesBodyUsesInputAndOutputLimit() throws Exception {
        JSONObject body = chat(ProviderWire.OPENAI_RESPONSES, false, true, 4);
        assertEquals(16, body.getInt("max_output_tokens"));
        assertFalse(body.getBoolean("store"));
        assertTrue(body.getBoolean("stream"));
        assertEquals("low", body.getJSONObject("reasoning").getString("effort"));
        assertFalse(body.has("messages"));
        assertFalse(body.has("max_tokens"));
        JSONArray input = body.getJSONArray("input");
        assertEquals("developer", input.getJSONObject(0).getString("role"));
        assertEquals("rules", input.getJSONObject(0).getString("content"));
        JSONObject user = input.getJSONObject(1);
        assertEquals("user", user.getString("role"));
        assertEquals(
            "scene",
            user.getJSONArray("content").getJSONObject(0).getString("text")
        );
        assertEquals("input_text", user.getJSONArray("content").getJSONObject(0).getString("type"));
    }

    @Test
    public void responsesWithoutThinkingUsesSystemRole() throws Exception {
        JSONObject body = chat(ProviderWire.OPENAI_RESPONSES, false, false, 32);
        assertEquals("system", body.getJSONArray("input").getJSONObject(0).getString("role"));
        assertFalse(body.has("reasoning"));
        assertEquals(32, body.getInt("max_output_tokens"));
    }

    @Test
    public void mergedSystemPromptDropsTheSystemRole() throws Exception {
        JSONObject responses = chat(ProviderWire.OPENAI_RESPONSES, true, false, 32);
        JSONArray input = responses.getJSONArray("input");
        assertEquals(1, input.length());
        assertEquals("user", input.getJSONObject(0).getString("role"));
        assertTrue(input.getJSONObject(0).getJSONArray("content").getJSONObject(0)
            .getString("text").contains("<instructions>\nrules"));

        JSONObject openAi = chat(ProviderWire.OPENAI, true, false, 32);
        assertEquals(1, openAi.getJSONArray("messages").length());
        assertEquals("user", openAi.getJSONArray("messages").getJSONObject(0).getString("role"));

        JSONObject anthropic = chat(ProviderWire.ANTHROPIC, true, true, 64);
        assertFalse(anthropic.has("system"));
        assertEquals(64, anthropic.getInt("max_tokens"));
        assertEquals(2048, anthropic.getJSONObject("thinking").getInt("budget_tokens"));

        JSONObject gemini = chat(ProviderWire.GOOGLE, true, false, 64);
        assertFalse(gemini.has("systemInstruction"));
        assertTrue(gemini.getJSONArray("contents").getJSONObject(0)
            .getJSONArray("parts").getJSONObject(0).getString("text").contains("rules"));
    }

    @Test
    public void anthropicBodyKeepsMessagesShape() throws Exception {
        JSONObject body = chat(ProviderWire.ANTHROPIC, false, false, 64);
        assertEquals("rules", body.getString("system"));
        assertEquals("scene", body.getJSONArray("messages").getJSONObject(0).getString("content"));
        assertFalse(body.has("stream"));
        assertFalse(body.has("thinking"));
    }

    @Test
    public void geminiUsesBudgetOrLevelByModelGeneration() throws Exception {
        JSONObject older = ProviderWire.buildChatBody(
            ProviderWire.GOOGLE, "gemini-2.5-flash", "rules", "scene",
            false, null, 100, true, "low", 2048
        );
        assertEquals(
            2048,
            older.getJSONObject("generationConfig")
                .getJSONObject("thinkingConfig")
                .getInt("thinkingBudget")
        );
        assertEquals(100, older.getJSONObject("generationConfig").getInt("maxOutputTokens"));
        assertFalse(older.has("stream"));

        JSONObject newer = ProviderWire.buildChatBody(
            ProviderWire.GOOGLE, "vendor-gemini-4-argon", "rules", "scene",
            false, null, 100, true, "xhigh", 16384
        );
        assertEquals(
            "HIGH",
            newer.getJSONObject("generationConfig")
                .getJSONObject("thinkingConfig")
                .getString("thinkingLevel")
        );
    }

    @Test
    public void endpointsKeepExistingOpenAiAndAnthropicPaths() {
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            ProviderWire.resolveGenerationEndpoint(ProviderWire.OPENAI, "", "m", true)
        );
        assertEquals(
            "https://relay.example/v1/chat/completions",
            ProviderWire.resolveGenerationEndpoint(
                ProviderWire.OPENAI, "https://relay.example/v1", "m", true
            )
        );
        assertEquals(
            "https://relay.example/v1/chat/completions",
            ProviderWire.resolveGenerationEndpoint(
                ProviderWire.OPENAI,
                "https://relay.example/v1/chat/completions",
                "m",
                false
            )
        );
        assertEquals(
            "https://api.anthropic.com/v1/messages",
            ProviderWire.resolveGenerationEndpoint(ProviderWire.ANTHROPIC, "", "m", true)
        );
        assertEquals(
            "https://gateway.example/anthropic/v1/messages",
            ProviderWire.resolveGenerationEndpoint(
                ProviderWire.ANTHROPIC, "https://gateway.example/anthropic", "m", true
            )
        );
        assertEquals(
            "https://gateway.example/v1/messages",
            ProviderWire.resolveGenerationEndpoint(
                ProviderWire.ANTHROPIC, "https://gateway.example/v1/messages", "m", true
            )
        );
    }

    @Test
    public void responsesAndGeminiEndpoints() {
        assertEquals(
            "https://api.openai.com/v1/responses",
            ProviderWire.resolveGenerationEndpoint(ProviderWire.OPENAI_RESPONSES, "", "m", true)
        );
        assertEquals(
            "https://relay.example/v1/responses",
            ProviderWire.resolveGenerationEndpoint(
                ProviderWire.OPENAI_RESPONSES,
                "https://relay.example/v1/chat/completions",
                "m",
                true
            )
        );
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent",
            ProviderWire.resolveGenerationEndpoint(
                ProviderWire.GOOGLE, "", "models/gemini-2.0-flash", false
            )
        );
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:streamGenerateContent?alt=sse",
            ProviderWire.resolveGenerationEndpoint(
                ProviderWire.GOOGLE, "", "gemini-2.0-flash", true
            )
        );
        assertEquals(
            "https://opencode.ai/inference/go/google/v1beta/models/gemini-3-flash:generateContent",
            ProviderWire.resolveGenerationEndpoint(
                ProviderWire.GOOGLE,
                "https://opencode.ai/inference/go/google/v1beta",
                "gemini-3-flash",
                false
            )
        );
    }

    @Test
    public void modelListsFollowTheProtocolAndGoPublishesOneList() throws Exception {
        assertEquals(
            "https://api.openai.com/v1/models",
            ProviderWire.resolveModelsEndpoint(ProviderWire.OPENAI, "")
        );
        assertEquals(
            "https://api.openai.com/v1/models",
            ProviderWire.resolveModelsEndpoint(
                ProviderWire.OPENAI_RESPONSES, "https://api.openai.com/v1/responses"
            )
        );
        assertEquals(
            "https://api.anthropic.com/v1/models",
            ProviderWire.resolveModelsEndpoint(ProviderWire.ANTHROPIC, "")
        );
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models",
            ProviderWire.resolveModelsEndpoint(ProviderWire.GOOGLE, "")
        );
        assertEquals(
            "https://opencode.ai/inference/go/v1/models",
            ProviderWire.resolveModelsEndpoint(
                ProviderWire.ANTHROPIC,
                "https://opencode.ai/inference/go/anthropic/v1/messages"
            )
        );
        assertEquals(
            "https://opencode.ai/zen/go/v1/models",
            ProviderWire.resolveModelsEndpoint(
                ProviderWire.OPENAI, "https://opencode.ai/zen/go/v1/chat/completions"
            )
        );
        List<String> openAi = ProviderWire.parseModelIds(
            "{\"data\":[{\"id\":\"a\"},{\"id\":\"a\"},{\"id\":\"b\"}]}"
        );
        assertEquals(List.of("a", "b"), openAi);
        List<String> gemini = ProviderWire.parseModelIds(
            "{\"models\":[{\"name\":\"models/gemini-2.0-flash\"}]}"
        );
        assertEquals(List.of("gemini-2.0-flash"), gemini);
    }

    @Test
    public void completeAndStreamParsers() throws Exception {
        ProviderWire.ParsedText openAi = ProviderWire.parseComplete(
            ProviderWire.OPENAI,
            new JSONObject("{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"hi\"}}]}"),
            false
        );
        assertEquals("hi", openAi.text);
        assertEquals("stop", openAi.stopReason);

        ProviderWire.ParsedText responses = ProviderWire.parseComplete(
            ProviderWire.OPENAI_RESPONSES,
            new JSONObject("{\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"yo\"}]}]}"),
            false
        );
        assertEquals("yo", responses.text);
        assertEquals("stop", responses.stopReason);
        assertTrue(ProviderWire.isNormalStop(ProviderWire.OPENAI_RESPONSES, responses.stopReason));

        ProviderWire.ParsedText gemini = ProviderWire.parseComplete(
            ProviderWire.GOOGLE,
            new JSONObject("{\"candidates\":[{\"finishReason\":\"STOP\",\"content\":{\"parts\":[{\"thought\":true,\"text\":\"secret\"},{\"text\":\"plain\"}]}}]}"),
            false
        );
        assertEquals("plain", gemini.text);
        assertEquals("stop", gemini.stopReason);

        ProviderWire.StreamProgress progress = new ProviderWire.StreamProgress();
        String delta = ProviderWire.parseStreamEvent(
            ProviderWire.OPENAI_RESPONSES,
            "response.output_text.delta",
            "{\"type\":\"response.output_text.delta\",\"delta\":\"A\"}",
            progress,
            false
        );
        assertEquals("A", delta);
        String again = ProviderWire.parseStreamEvent(
            ProviderWire.OPENAI_RESPONSES,
            "response.completed",
            "{\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"AB\"}]}]}}",
            progress,
            false
        );
        assertEquals("", again);
        assertTrue(progress.terminalEventSeen);
        assertTrue(progress.streamTerminated);
        assertEquals("stop", progress.stopReason);

        ProviderWire.StreamProgress openAiStream = new ProviderWire.StreamProgress();
        ProviderWire.parseStreamEvent(
            ProviderWire.OPENAI, "",
            "{\"choices\":[{\"delta\":{\"content\":\"x\"},\"finish_reason\":\"stop\"}]}",
            openAiStream,
            false
        );
        assertTrue(openAiStream.terminalEventSeen);
        assertFalse(openAiStream.streamTerminated);
        ProviderWire.parseStreamEvent(ProviderWire.OPENAI, "", "[DONE]", openAiStream, false);
        assertTrue(openAiStream.streamTerminated);

        ProviderWire.StreamProgress anthropic = new ProviderWire.StreamProgress();
        assertEquals(
            "t",
            ProviderWire.parseStreamEvent(
                ProviderWire.ANTHROPIC,
                "content_block_delta",
                "{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"t\"}}",
                anthropic,
                false
            )
        );
        ProviderWire.parseStreamEvent(
            ProviderWire.ANTHROPIC,
            "message_delta",
            "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}",
            anthropic,
            false
        );
        assertFalse(anthropic.terminalEventSeen);
        assertEquals("end_turn", anthropic.stopReason);
        ProviderWire.parseStreamEvent(
            ProviderWire.ANTHROPIC, "message_stop", "{\"type\":\"message_stop\"}", anthropic, false
        );
        assertTrue(anthropic.terminalEventSeen);
        assertTrue(anthropic.streamTerminated);
        assertTrue(ProviderWire.isNormalStop(ProviderWire.ANTHROPIC, anthropic.stopReason));

        ProviderWire.StreamProgress google = new ProviderWire.StreamProgress();
        assertEquals(
            "g",
            ProviderWire.parseStreamEvent(
                ProviderWire.GOOGLE,
                "",
                "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"g\"}]},\"finishReason\":\"STOP\"}]}",
                google,
                false
            )
        );
        assertTrue(google.streamTerminated);
        assertEquals("stop", google.stopReason);
    }

    @Test
    public void sessionIdIsStableInsideOneTaskAndDistinctAcrossTasks() {
        String task = "job-42";
        String main = OpenCodeSession.idFor(OpenCodeSession.translationTask(task));
        String retry = OpenCodeSession.idFor(OpenCodeSession.translationTask(task));
        String repair = OpenCodeSession.idFor(OpenCodeSession.translationTask(task));
        String continuation = OpenCodeSession.idFor(OpenCodeSession.translationTask(task));
        String otherTask = OpenCodeSession.idFor(OpenCodeSession.translationTask("job-43"));
        String summary = OpenCodeSession.idFor(OpenCodeSession.summaryTask(task));

        assertEquals(main, retry);
        assertEquals(main, repair);
        assertEquals(main, continuation);
        assertTrue(main.matches("het_[0-9a-f]{32}"));
        assertFalse(main.equals(otherTask));
        assertFalse(main.equals(summary));
        assertFalse(otherTask.equals(summary));
    }

    @Test
    public void goEndpointsSendTheSessionHeaderAutomatically() {
        String scope = OpenCodeSession.translationTask("job-42");
        String expected = OpenCodeSession.idFor(scope);
        String[] goUrls = {
            "https://opencode.ai/zen/go",
            "https://opencode.ai/zen/go/v1/chat/completions",
            "https://OPENCODE.AI/inference/go/openai/v1/responses",
            "https://opencode.ai/inference/go/anthropic/v1/messages",
            "https://opencode.ai/inference/go/google/v1beta/models/gemini-3-flash:generateContent",
            "http://api.opencode.ai/zen/go/v1"
        };
        for (String url : goUrls) {
            assertTrue(url, OpenCodeSession.isGoEndpoint(url));
            Map<String, String> headers = ProviderWire.generationHeaders(
                ProviderWire.OPENAI, "sk-test", url, "auto", scope, UA, false
            );
            assertEquals(url, expected, headers.get(OpenCodeSession.HEADER));
            assertEquals(UA, headers.get("User-Agent"));
            assertTrue(headers.get("User-Agent").startsWith("HousamoEmbedTrans/"));
        }
        assertFalse(OpenCodeSession.isGoEndpoint("https://api.openai.com/v1/chat/completions"));
        assertFalse(OpenCodeSession.isGoEndpoint("https://opencode.ai/inference/openai/v1/chat/completions"));
        assertFalse(OpenCodeSession.isGoEndpoint("https://opencode.ai/inference/google/v1"));
        assertFalse(OpenCodeSession.isGoEndpoint("https://evilopencode.ai/zen/go"));

        Map<String, String> plain = ProviderWire.generationHeaders(
            ProviderWire.OPENAI,
            "sk-test",
            "https://api.openai.com/v1/chat/completions",
            "auto",
            null,
            UA,
            false
        );
        assertFalse(plain.containsKey(OpenCodeSession.HEADER));
        assertEquals("Bearer sk-test", plain.get("Authorization"));
        assertFalse(plain.containsKey("x-api-key"));
    }

    @Test
    public void manualSessionSwitchAndProtocolAuth() {
        String proxy = "https://proxy.example/v1/chat/completions";
        String scope = OpenCodeSession.summaryTask("sum-1");
        Map<String, String> always = ProviderWire.generationHeaders(
            ProviderWire.OPENAI_RESPONSES, "sk-test", proxy, "always", scope, UA, false
        );
        assertEquals(OpenCodeSession.idFor(scope), always.get("x-opencode-session"));
        Map<String, String> retry = ProviderWire.generationHeaders(
            ProviderWire.OPENAI_RESPONSES, "sk-test", proxy, "always", scope, UA, false
        );
        assertEquals(always.get("x-opencode-session"), retry.get("x-opencode-session"));

        Map<String, String> off = ProviderWire.generationHeaders(
            ProviderWire.OPENAI,
            "sk-test",
            "https://opencode.ai/zen/go/v1/chat/completions",
            "off",
            scope,
            UA,
            false
        );
        assertFalse(off.containsKey("x-opencode-session"));

        Map<String, String> anthropicGo = ProviderWire.generationHeaders(
            ProviderWire.ANTHROPIC,
            "sk-ant",
            "https://opencode.ai/inference/go/anthropic/v1/messages",
            "auto",
            scope,
            UA,
            true
        );
        assertEquals("sk-ant", anthropicGo.get("x-api-key"));
        assertEquals("2023-06-01", anthropicGo.get("anthropic-version"));
        assertEquals("Bearer sk-ant", anthropicGo.get("Authorization"));
        assertEquals("extended-thinking-2025-02-19", anthropicGo.get("anthropic-beta"));
        assertEquals(OpenCodeSession.idFor(scope), anthropicGo.get("x-opencode-session"));

        Map<String, String> anthropicOfficial = ProviderWire.generationHeaders(
            ProviderWire.ANTHROPIC,
            "sk-ant",
            "https://api.anthropic.com/v1/messages",
            "auto",
            null,
            UA,
            false
        );
        assertEquals("sk-ant", anthropicOfficial.get("x-api-key"));
        assertFalse(anthropicOfficial.containsKey("Authorization"));
        assertFalse(anthropicOfficial.containsKey("x-opencode-session"));
        assertFalse(anthropicOfficial.containsKey("anthropic-beta"));

        Map<String, String> gemini = ProviderWire.generationHeaders(
            ProviderWire.GOOGLE,
            "goog",
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent",
            "auto",
            null,
            UA,
            false
        );
        assertEquals("goog", gemini.get("x-goog-api-key"));
        assertFalse(gemini.containsKey("Authorization"));

        Map<String, String> geminiGo = ProviderWire.generationHeaders(
            ProviderWire.GOOGLE,
            "goog",
            "https://opencode.ai/inference/go/google/v1beta/models/gemini-3-flash:generateContent",
            "auto",
            scope,
            UA,
            false
        );
        assertEquals("goog", geminiGo.get("x-goog-api-key"));
        assertEquals("Bearer goog", geminiGo.get("Authorization"));
        assertTrue(geminiGo.containsKey("x-opencode-session"));

        Map<String, String> models = ProviderWire.modelListHeaders(
            ProviderWire.OPENAI,
            "sk-test",
            "https://opencode.ai/inference/go/v1/models",
            UA
        );
        assertFalse(models.containsKey("x-opencode-session"));
        assertEquals("Bearer sk-test", models.get("Authorization"));
        assertTrue(models.get("User-Agent").startsWith("HousamoEmbedTrans/"));
    }

    @Test
    public void missingScopeIsRejectedOnlyWhenTheHeaderIsRequired() {
        boolean threw = false;
        try {
            ProviderWire.generationHeaders(
                ProviderWire.OPENAI,
                "sk-test",
                "https://opencode.ai/zen/go/v1/responses",
                "auto",
                "  ",
                UA,
                false
            );
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        assertTrue(threw);
        assertNull(OpenCodeSession.modelsUrl("https://api.openai.com/v1"));
    }

    private static JSONObject chat(
        String protocol,
        boolean merge,
        boolean thinking,
        Integer maxTokens
    ) throws Exception {
        Boolean stream = ProviderWire.GOOGLE.equals(protocol) ? null : Boolean.TRUE;
        if (!thinking && ProviderWire.ANTHROPIC.equals(protocol)) {
            stream = null;
        }
        return ProviderWire.buildChatBody(
            protocol,
            "demo",
            "rules",
            "scene",
            merge,
            stream,
            maxTokens,
            thinking,
            "low",
            2048
        );
    }
}
