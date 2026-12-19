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
import org.json.JSONArray;
import org.json.JSONObject;

/** Gemini Live Interactions signaling. Long-lived API keys are read from the
 * encrypted Android Keystore store and exchanged for a short-lived session token. */
final class SkydiveSignaling implements AutoCloseable {
    record Answer(String id, String sdp, String type) {}
    interface Login { String current(int remainingMs) throws Exception; }

    static final class Status extends IOException {
        final int code;
        final String category;
        Status(int code, InputStream detail) {
            this.code = code;
            this.category = category(code, detail);
        }
        boolean accessDenied() {
            return "api_key".equals(category);
        }
        private static String category(int code, InputStream detail) {
            if (detail == null) return code == 401 || code == 403 ? "api_key" : "";
            try (detail) {
                String message = new String(detail.readNBytes(8192), StandardCharsets.UTF_8)
                    .toLowerCase(java.util.Locale.ROOT);
                if (message.contains("quota") || message.contains("resource_exhausted")) return "quota";
                if (message.contains("api key") || message.contains("api_key") ||
                    message.contains("unauthenticated") || message.contains("permission_denied")) return "api_key";
                if (message.contains("model") || message.contains("not found")) return "model";
                if (message.contains("invalid_argument") || message.contains("validation")) return "request";
                return code == 401 || code == 403 ? "api_key" : "service";
            } catch (IOException ignored) { return "unreadable"; }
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
    private volatile HttpsURLConnection pending;

    SkydiveSignaling(Login login, LongSupplier clock, int budget, Executor cleanup) {
        this.login = login;
        this.clock = clock;
        this.budget = budget;
        this.cleanup = cleanup;
    }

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

        JSONObject created = post(API + "/interactions", interaction, apiKey, null, deadline);
        String id = created.optString("id", "");
        if (id.isBlank() || id.length() > 256) throw new IOException("Gemini returned an invalid interaction ID");

        JSONObject tokenBody = post(API + "/interactions/" + encodePath(id) + "/auth_tokens",
            new JSONObject(), apiKey, null, deadline);
        String token = tokenBody.optString("auth_token", "");
        if (!token.startsWith("auth_tokens/") || token.length() > 256)
            throw new IOException("Gemini did not return a valid session token");

        JSONObject answer = post(API + "/interactions/" + encodePath(id) + ":webrtc",
            new JSONObject().put("offer_sdp", sdp), null, token, deadline);
        String answerSdp = answer.optString("answer_sdp", "");
        if (!answerSdp.startsWith("v=0") || answerSdp.length() > 131072)
            throw new IOException("Gemini returned an invalid WebRTC answer");
        return new Answer(id, answerSdp, "gemini-live-1");
    }

    private static JSONObject computerTool(boolean ink) throws Exception {
        JSONObject properties = new JSONObject()
            .put("action", new JSONObject().put("type", "string").put("enum",
                new JSONArray().put("move").put("click").put("right_click").put("drag_start")
                    .put("drag_move").put("drag_end").put("scroll").put("type_text")
                    .put("press_key").put("wait").put("label").put("stop")
                    .put("draw").put("clear_annotations")))
            .put("x", new JSONObject().put("type", "integer").put("description", "Horizontal screen pixel"))
            .put("y", new JSONObject().put("type", "integer").put("description", "Vertical screen pixel"))
            .put("dx", new JSONObject().put("type", "integer").put("description", "Horizontal scroll pixels"))
            .put("dy", new JSONObject().put("type", "integer").put("description", "Vertical scroll pixels"))
            .put("button", new JSONObject().put("type", "string").put("enum", new JSONArray().put("left").put("right")))
            .put("text", new JSONObject().put("type", "string"))
            .put("key", new JSONObject().put("type", "string"))
            .put("ms", new JSONObject().put("type", "integer"))
            .put("tool", new JSONObject().put("type", "string").put("enum",
                new JSONArray().put("pen2").put("pen3").put("pen4").put("pen5").put("pen6").put("pen7")))
            .put("points", new JSONObject().put("type", "array")
                .put("items", new JSONObject().put("type", "string")))
            .put("color", new JSONObject().put("type", "string"))
            .put("size", new JSONObject().put("type", "number"));
        JSONObject parameters = new JSONObject().put("type", "object").put("properties", properties)
            .put("required", new JSONArray().put("action"));
        return new JSONObject().put("type", "function").put("name", "computer_action")
            .put("description", "Perform one safe, visible Android screen action. Use the current screen coordinates.")
            .put("parameters", parameters);
    }

    private JSONObject post(String address, JSONObject body, String apiKey, String token, long deadline)
            throws Exception {
        // Live Interactions ephemeral tokens are API-key credentials. The
        // official SDK sends them in x-goog-api-key, never in the URL query.
        HttpsURLConnection request = (HttpsURLConnection) new URL(address).openConnection();
        pending = request;
        try {
            request.setInstanceFollowRedirects(false);
            request.setUseCaches(false);
            request.setConnectTimeout(remaining(deadline));
            request.setReadTimeout(remaining(deadline));
            request.setRequestMethod("POST");
            request.setDoOutput(true);
            request.setRequestProperty("User-Agent", "Jarvis-Android/1");
            request.setRequestProperty("Content-Type", "application/json");
            if (token != null) request.setRequestProperty("x-goog-api-key", token);
            else if (apiKey != null) request.setRequestProperty("x-goog-api-key", apiKey);
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            request.setFixedLengthStreamingMode(bytes.length);
            try (var out = request.getOutputStream()) {
                remaining(deadline);
                out.write(bytes);
            }
            request.setReadTimeout(remaining(deadline));
            int status = request.getResponseCode();
            if (status / 100 != 2) {
                InputStream error = request.getErrorStream();
                throw new Status(status, error);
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
                return new JSONObject(result.toString(StandardCharsets.UTF_8));
            }
        } finally {
            pending = null;
            request.disconnect();
        }
    }

    private int remaining(long deadline) throws IOException {
        long ms = deadline - clock.getAsLong();
        if (closed || ms <= 0) throw new IOException("Gemini connection timed out");
        return (int) ms;
    }

    private static String encodePath(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    @Override public void close() {
        closed = true;
        HttpsURLConnection request = pending;
        if (request != null) {
            try { cleanup.execute(request::disconnect); }
            catch (java.util.concurrent.RejectedExecutionException ignored) { }
        }
    }
}
