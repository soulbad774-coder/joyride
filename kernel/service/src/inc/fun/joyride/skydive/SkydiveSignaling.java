package inc.fun.joyride.skydive;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;
import javax.net.ssl.HttpsURLConnection;
import android.util.Log;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONArray;
import org.json.JSONObject;

/** Gemini Live Interactions signaling. Long-lived API keys are read from the
 * encrypted Android Keystore store and exchanged for a short-lived session token. */
final class SkydiveSignaling implements AutoCloseable {
    record Answer(String id, String sdp, String type) {}
    interface Login { String current(int remainingMs) throws Exception; }

    static final class Cancelled extends IOException {
        Cancelled() { super("Gemini signaling was cancelled"); }
    }

    private record ErrorBody(String raw, String safe) {}

    static final class Status extends IOException {
        final String stage;
        final int code;
        final String category;
        final String snippet;
        final String responseKeys;

        Status(String stage, int code, InputStream detail) {
            this(stage, code, readErrorBody(detail));
        }

        private Status(String stage, int code, ErrorBody body) {
            super("Gemini " + stage + " failed with HTTP " + code + " [" +
                category(code, body.raw()) + "]: " + body.safe());
            this.stage = stage;
            this.code = code;
            this.category = category(code, body.raw());
            this.snippet = body.safe();
            this.responseKeys = safeKeys(body.raw());
        }

        public boolean accessDenied() { return "api_key".equals(category); }

        private static ErrorBody readErrorBody(InputStream detail) {
            if (detail == null) return new ErrorBody("", "No error body returned");
            try (detail) {
                String raw = new String(detail.readNBytes(8192), StandardCharsets.UTF_8);
                String safe = raw.replaceAll("(?i)([\\\"']?(?:x-goog-api-key|authorization|auth_token|api[_ -]?key)[\\\"']?\\s*[:=]\\s*[\\\"']?)[^\\\"'\\s,}]+", "$1[REDACTED]")
                    .replaceAll("(?i)auth_tokens/[^\\s\\\"']+", "auth_tokens/[REDACTED]")
                    .replaceAll("(?i)(AIza[0-9A-Za-z_-]{20,}|AQ\\.[0-9A-Za-z._-]{16,})", "[REDACTED_KEY]")
                    .replaceAll("[\\p{Cntrl}&&[^\\r\\n\\t]]", " ")
                    .trim();
                if (safe.isEmpty()) safe = "Empty error body";
                if (safe.length() > 2048) safe = safe.substring(0, 2048) + "…";
                return new ErrorBody(raw, safe);
            } catch (IOException ignored) {
                return new ErrorBody("", "Could not read error body");
            }
        }

        private static String category(int code, String raw) {
            String message = raw.toLowerCase(java.util.Locale.ROOT);
            if (message.contains("quota") || message.contains("resource_exhausted")) return "quota";
            if (message.contains("api key") || message.contains("api_key") ||
                message.contains("unauthenticated") || message.contains("permission_denied")) return "api_key";
            if (message.contains("model") || message.contains("not found")) return "model";
            if (message.contains("invalid_argument") || message.contains("validation")) return "request";
            return code == 401 || code == 403 ? "api_key" : "service";
        }
    }

    private static final String API = "https://generativelanguage.googleapis.com/v1beta";
    private static final String MODEL = "gemini-live-1";
    private static final String INSTRUCTION =
        "You are Jarvis, a concise and capable Android computer-use assistant. Speak in a calm, deep, mature, professional male voice. " +
        "You can see the user's shared Android screen and hear the user. Speak naturally and follow the user's language. " +
        "Use the computer_action function for every device interaction; never claim an action succeeded until its function result confirms it. " +
        "The action field must be one of move, click, right_click, drag_start, drag_move, drag_end, scroll, type_text, " +
        "press_key, wait, label, stop, draw, or clear_annotations. Coordinates x/y are screen pixels. Move before clicking. " +
        "Use type_text for text entry, press_key for keys, dx/dy for scroll, drag_start then drag_move then drag_end for dragging, " +
        "and draw with points formatted as x,y strings. Wait only for short pauses. " +
        "Inspect the visible screen before acting. Ask for confirmation before purchases, payments, sending messages, deleting data, " +
        "or other consequential actions. Do not bypass security, authentication, or permission prompts.";

    private final Login login;
    private final LongSupplier clock;
    private final int budget;
    private final Executor cleanup;
    private volatile boolean closed;
    private final Set<HttpsURLConnection> activeRequests = ConcurrentHashMap.newKeySet();

    SkydiveSignaling(Login login, LongSupplier clock, int budget, Executor cleanup) {
        if (budget <= 0) throw new IllegalArgumentException("Signaling budget must be milliseconds greater than zero");
        this.login = login;
        this.clock = clock;
        this.budget = budget;
        this.cleanup = cleanup;
    }

    // Both clock values and budget are milliseconds (elapsedRealtime + ms).
    Answer answer(String sdp, boolean ink) throws Exception {
        long deadline = clock.getAsLong() + budget;
        String apiKey = login.current(remaining(deadline));
        if (apiKey == null || apiKey.isBlank()) throw new IOException("Gemini API key required");

        JSONObject interaction = new JSONObject()
            .put("model", MODEL)
            .put("store", false)
            .put("system_instruction", INSTRUCTION)
            .put("tools", new JSONArray().put(computerTool(ink)))
            .put("generation_config", new JSONObject()
                .put("thinking_level", "low")
                .put("speech_config", new JSONArray().put(
                    new JSONObject().put("voice", "Charon"))));

        JSONObject created = post("interactions.create", API + "/interactions", interaction, apiKey, null, deadline);
        String id = created.optString("id", "");
        if (id.isBlank() || id.length() > 256) throw new IOException("Gemini returned an invalid interaction ID");

        JSONObject tokenBody = post("auth_tokens.create", API + "/interactions/" + encodePath(id) + "/auth_tokens",
            new JSONObject(), apiKey, null, deadline);
        String token = tokenBody.optString("auth_token", "");
        if (!token.startsWith("auth_tokens/") || token.length() > 256)
            throw new IOException("Gemini did not return a valid session token");

        Log.i("Jarvis", "Gemini SDP offer ready: interactionIdPresent=true, sdpBytes=" +
            sdp.getBytes(StandardCharsets.UTF_8).length);
        // Official Live Interactions WebRTC REST contract authenticates this exchange
        // with ?auth_token=..., not x-goog-api-key. The API key is only used to mint
        // the interaction and its scoped token.
        String webrtcUrl = API + "/interactions/" + encodePath(id) +
            ":webrtc?auth_token=" + URLEncoder.encode(token, StandardCharsets.UTF_8);
        JSONObject answer = post("webrtc.exchange", webrtcUrl,
            new JSONObject().put("offer_sdp", sdp), null, null, deadline);
        String answerSdp = answer.optString("answer_sdp", "");
        if (answerSdp.isBlank() || answerSdp.length() > 131072)
            throw new IOException("Gemini returned a missing or oversized WebRTC answer");
        Log.i("Jarvis", "Gemini SDP answer received: sdpBytes=" +
            answerSdp.getBytes(StandardCharsets.UTF_8).length);
        Log.i("Jarvis", "Gemini WebRTC answer SDP bytes=" + answerSdp.getBytes(StandardCharsets.UTF_8).length);
        return new Answer(id, answerSdp, "gemini-live-1");
    }

    private static JSONObject computerTool(boolean ink) throws Exception {
        JSONArray actions = new JSONArray().put("move").put("click").put("right_click")
            .put("drag_start").put("drag_move").put("drag_end").put("scroll")
            .put("type_text").put("press_key").put("wait").put("label").put("stop");
        if (ink) actions.put("draw").put("clear_annotations");
        JSONObject properties = new JSONObject()
            .put("action", new JSONObject().put("type", "string").put("enum", actions))
            .put("x", new JSONObject().put("type", "integer").put("description", "Horizontal screen pixel"))
            .put("y", new JSONObject().put("type", "integer").put("description", "Vertical screen pixel"))
            .put("dx", new JSONObject().put("type", "integer").put("description", "Horizontal scroll pixels"))
            .put("dy", new JSONObject().put("type", "integer").put("description", "Vertical scroll pixels"))
            .put("button", new JSONObject().put("type", "string").put("enum", new JSONArray().put("left").put("right")))
            .put("text", new JSONObject().put("type", "string"))
            .put("key", new JSONObject().put("type", "string"))
            .put("ms", new JSONObject().put("type", "integer"));
        if (ink) {
            properties.put("tool", new JSONObject().put("type", "string").put("enum",
                    new JSONArray().put("pen2").put("pen3").put("pen4").put("pen5").put("pen6").put("pen7")))
                .put("points", new JSONObject().put("type", "array")
                    .put("items", new JSONObject().put("type", "string")))
                .put("color", new JSONObject().put("type", "string"))
                .put("size", new JSONObject().put("type", "number"));
        }
        JSONObject parameters = new JSONObject().put("type", "object").put("properties", properties)
            .put("required", new JSONArray().put("action"));
        return new JSONObject().put("type", "function").put("name", "computer_action")
            .put("description", "Perform one safe, visible Android screen action. Use the current screen coordinates.")
            .put("parameters", parameters);
    }

    private JSONObject post(String stage, String address, JSONObject body, String apiKey,
                             String token, long deadline) throws Exception {
        ensureOpen();
        HttpsURLConnection request = (HttpsURLConnection) new URL(address).openConnection();
        activeRequests.add(request);
        try {
            ensureOpen();
            request.setInstanceFollowRedirects(false);
            request.setUseCaches(false);
            request.setConnectTimeout(remaining(deadline));
            request.setReadTimeout(remaining(deadline));
            request.setRequestMethod("POST");
            request.setDoOutput(true);
            request.setRequestProperty("User-Agent", "Jarvis-Android/1");
            request.setRequestProperty("Content-Type", "application/json");
            if (apiKey != null) request.setRequestProperty("x-goog-api-key", apiKey);
            Log.i("Jarvis", "Gemini " + stage + " requestKeys=" + keys(body));
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            request.setFixedLengthStreamingMode(bytes.length);
            try (var out = request.getOutputStream()) {
                ensureOpen();
                remaining(deadline);
                out.write(bytes);
            }
            request.setReadTimeout(remaining(deadline));
            ensureOpen();
            int status = request.getResponseCode();
            if (status / 100 != 2) {
                Status error = new Status(stage, status, request.getErrorStream());
                Log.e("Jarvis", "Gemini stage=" + stage + " HTTP " + status +
                    " errorBody=" + error.snippet + " responseKeys=" + error.responseKeys);
                throw error;
            }
            try (InputStream in = request.getInputStream()) {
                ByteArrayOutputStream result = new ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                while (true) {
                    request.setReadTimeout(remaining(deadline));
                    int n = in.read(chunk);
                    if (n < 0) break;
                    if (result.size() + n > 131072) throw new IOException("Oversized Gemini response");
                    result.write(chunk, 0, n);
                }
                ensureOpen();
                JSONObject response = new JSONObject(result.toString(StandardCharsets.UTF_8));
                Log.i("Jarvis", "Gemini stage=" + stage + " HTTP " + status +
                    " responseKeys=" + keys(response));
                return response;
            }
        } catch (Status error) {
            throw error;
        } catch (Cancelled error) {
            throw error;
        } catch (Exception error) {
            Log.w("Jarvis", "Gemini " + stage + " transport failed: " +
                error.getClass().getSimpleName() + " " + safeMessage(error.getMessage()));
            throw error;
        } finally {
            activeRequests.remove(request);
            request.disconnect();
        }
    }

    private static String safeKeys(String raw) {
        try { return keys(new JSONObject(raw)); }
        catch (Exception ignored) { return "unparsed"; }
    }

    private static String keys(JSONObject object) {
        java.util.ArrayList<String> names = new java.util.ArrayList<>();
        java.util.Iterator<String> iterator = object.keys();
        while (iterator.hasNext()) names.add(iterator.next());
        java.util.Collections.sort(names);
        return names.toString();
    }

    private static String safeMessage(String value) {
        if (value == null) return "";
        String safe = value.replaceAll("(?i)(AIza[0-9A-Za-z_-]{20,}|AQ\\.[0-9A-Za-z._-]{16,}|auth_tokens/[^\\s]+)", "[REDACTED]");
        return safe.length() > 240 ? safe.substring(0, 240) : safe;
    }

    private void ensureOpen() throws Cancelled {
        if (closed) throw new Cancelled();
    }

    private int remaining(long deadline) throws IOException {
        if (closed) throw new Cancelled();
        long ms = deadline - clock.getAsLong();
        if (ms <= 0) throw new IOException("Gemini signaling timed out");
        return (int) Math.min(Integer.MAX_VALUE, ms);
    }

    private static String encodePath(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    @Override public void close() {
        closed = true;
        for (HttpsURLConnection request : activeRequests) {
            try { cleanup.execute(request::disconnect); }
            catch (java.util.concurrent.RejectedExecutionException ignored) {
                request.disconnect();
            }
        }
    }
}
