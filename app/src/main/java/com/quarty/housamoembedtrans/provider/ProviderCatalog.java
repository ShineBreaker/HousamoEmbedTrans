package com.quarty.housamoembedtrans.provider;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Built-in Pi provider presets. Each preset class is registered in {@link #all()}. */
public final class ProviderCatalog {
    public static final String CUSTOM = "";
    public static final String FIELD_RESOURCE = "resource";
    public static final String FIELD_ACCOUNT = "account";
    public static final String FIELD_GATEWAY = "gateway";

    private ProviderCatalog() {
        throw new AssertionError("No instances");
    }

    public static List<ProviderPreset> all() {
        List<ProviderPreset> presets = new ArrayList<>();
        Collections.addAll(presets, PRESETS);
        return Collections.unmodifiableList(presets);
    }

    public static ProviderPreset find(String id) {
        if (id == null || id.trim().isEmpty() || "custom".equals(id)) {
            return null;
        }
        String wanted = id.trim();
        for (ProviderPreset preset : PRESETS) {
            if (preset.id.equals(wanted)) {
                return preset;
            }
        }
        return null;
    }

    /**
     * Uses the saved URL, then substitutes preset placeholders. A URL the user
     * already rewrote without placeholders is left unchanged.
     */
    public static String resolveBaseUrl(
        String presetId,
        String configuredBaseUrl,
        JSONObject fields
    ) {
        ProviderPreset preset = find(presetId);
        String url = configuredBaseUrl == null ? "" : configuredBaseUrl.trim();
        if (url.isEmpty() && preset != null) {
            url = preset.baseUrl;
        }
        return substitute(url, fields);
    }

    static String substitute(String url, JSONObject fields) {
        String resolved = url;
        resolved = replaceToken(resolved, FIELD_RESOURCE, fields);
        resolved = replaceToken(resolved, FIELD_ACCOUNT, fields);
        resolved = replaceToken(resolved, FIELD_GATEWAY, fields);
        if (resolved.indexOf('{') >= 0) {
            throw new IllegalArgumentException(
                "provider URL still contains an unfilled placeholder"
            );
        }
        return resolved;
    }

    private static String replaceToken(String url, String field, JSONObject fields) {
        String token = "{" + field + "}";
        if (!url.contains(token)) {
            return url;
        }
        String value = fields == null ? "" : fields.optString(field, "").trim();
        if (value.isEmpty() || value.indexOf('/') >= 0 || value.indexOf(' ') >= 0
            || value.indexOf('{') >= 0) {
            throw new IllegalArgumentException("provider field " + field + " is missing");
        }
        return url.replace(token, value);
    }

    private static final ProviderPreset[] PRESETS = {
        AntLingPreset.PRESET,
        AnthropicPreset.PRESET,
        AzurePreset.PRESET,
        BasetenPreset.PRESET,
        CerebrasPreset.PRESET,
        CloudflarePresets.GATEWAY,
        CloudflarePresets.WORKERS,
        DeepseekPreset.PRESET,
        FireworksPreset.PRESET,
        GithubCopilotPreset.PRESET,
        GooglePreset.PRESET,
        GroqPreset.PRESET,
        HuggingfacePreset.PRESET,
        KimiCodingPreset.PRESET,
        MetaPreset.PRESET,
        MinimaxPresets.GLOBAL,
        MinimaxPresets.CN,
        MistralPreset.PRESET,
        MoonshotPresets.GLOBAL,
        MoonshotPresets.CN,
        NvidiaPreset.PRESET,
        OpenaiPreset.PRESET,
        OpencodePresets.ZEN,
        OpencodePresets.GO,
        OpenRouterPreset.PRESET,
        QwenTokenPlanPresets.GLOBAL,
        QwenTokenPlanPresets.CN,
        QwenTokenPlanPresets.INDIVIDUAL,
        QwenTokenPlanPresets.INDIVIDUAL_CN,
        TogetherPreset.PRESET,
        VercelAiGatewayPreset.PRESET,
        XaiPreset.PRESET,
        XiaomiPresets.API,
        XiaomiPresets.AMS,
        XiaomiPresets.CN,
        XiaomiPresets.SGP,
        ZaiPresets.GLOBAL,
        ZaiPresets.CN,
    };
}
