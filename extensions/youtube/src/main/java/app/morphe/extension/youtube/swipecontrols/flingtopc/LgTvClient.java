package app.morphe.extension.youtube.swipecontrols.flingtopc;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Supplier;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;

/**
 * Plays the video on an LG TV with webOS and controls it, as a {@link RemoteTarget}.
 * <p>
 * Talks to the TV the same way the LG ThinQ app does: JSON messages over a WebSocket on port
 * 3001 (wss) or 3000 (ws). The first time, the TV asks to accept the phone, and then gives a
 * key that is kept in the settings so it does not ask again. The video opens in the YouTube
 * app of the TV at the given second. webOS has no command to seek in another app, and the
 * arrow keys only show the bar of YouTube, so a seek closes YouTube and opens the video again at
 * the new second. All network work runs on one thread, in order.
 */
final class LgTvClient implements RemoteTarget {

    static final String YOUTUBE_APP = "youtube.leanback.v4";

    private static final int CONNECT_TIMEOUT_MS = 3000;
    private static final int REQUEST_TIMEOUT_MS = 5000;
    /** Time the user has to accept the phone on the TV. */
    private static final int PAIRING_TIMEOUT_MS = 60000;
    /** YouTube on webOS ignores a new video while it is on screen, so it is closed first. */
    private static final long RELAUNCH_DELAY_MS = 1500;
    /** Taps on back or forward in this time make a single seek. */
    private static final long SEEK_SETTLE_MS = 600;
    /** YouTube needs a moment after a launch before the TV reports it in front. */
    private static final long LAUNCH_GRACE_MS = 8000;

    /** Registration of the LG Connect SDK, with the permissions it signs. Copied from PyWebOSTV. */
    private static final String REGISTRATION = "{\"forcePairing\":false,\"manifest\":{\"appVersion\":\"1.1\",\"manifestVersion\":1,\"permissions\":[\"LAUNCH\",\"LAUNCH_WEBAPP\",\"APP_TO_APP\",\"CLOSE\",\"TEST_OPEN\",\"TEST_PROTECTED\",\"CONTROL_AUDIO\",\"CONTROL_DISPLAY\",\"CONTROL_INPUT_JOYSTICK\",\"CONTROL_INPUT_MEDIA_RECORDING\",\"CONTROL_INPUT_MEDIA_PLAYBACK\",\"CONTROL_INPUT_TV\",\"CONTROL_POWER\",\"READ_APP_STATUS\",\"READ_CURRENT_CHANNEL\",\"READ_INPUT_DEVICE_LIST\",\"READ_NETWORK_STATE\",\"READ_RUNNING_APPS\",\"READ_TV_CHANNEL_LIST\",\"WRITE_NOTIFICATION_TOAST\",\"READ_POWER_STATE\",\"READ_COUNTRY_INFO\",\"READ_SETTINGS\",\"CONTROL_TV_SCREEN\",\"CONTROL_TV_STANBY\",\"CONTROL_FAVORITE_GROUP\",\"CONTROL_USER_INFO\",\"CHECK_BLUETOOTH_DEVICE\",\"CONTROL_BLUETOOTH\",\"CONTROL_TIMER_INFO\",\"STB_INTERNAL_CONNECTION\",\"CONTROL_RECORDING\",\"READ_RECORDING_STATE\",\"WRITE_RECORDING_LIST\",\"READ_RECORDING_LIST\",\"READ_RECORDING_SCHEDULE\",\"WRITE_RECORDING_SCHEDULE\",\"READ_STORAGE_DEVICE_LIST\",\"READ_TV_PROGRAM_INFO\",\"CONTROL_BOX_CHANNEL\",\"READ_TV_ACR_AUTH_TOKEN\",\"READ_TV_CONTENT_STATE\",\"READ_TV_CURRENT_TIME\",\"ADD_LAUNCHER_CHANNEL\",\"SET_CHANNEL_SKIP\",\"RELEASE_CHANNEL_SKIP\",\"CONTROL_CHANNEL_BLOCK\",\"DELETE_SELECT_CHANNEL\",\"CONTROL_CHANNEL_GROUP\",\"SCAN_TV_CHANNELS\",\"CONTROL_TV_POWER\",\"CONTROL_WOL\"],\"signatures\":[{\"signature\":\"eyJhbGdvcml0aG0iOiJSU0EtU0hBMjU2Iiwia2V5SWQiOiJ0ZXN0LXNpZ25pbmctY2VydCIsInNpZ25hdHVyZVZlcnNpb24iOjF9.hrVRgjCwXVvE2OOSpDZ58hR+59aFNwYDyjQgKk3auukd7pcegmE2CzPCa0bJ0ZsRAcKkCTJrWo5iDzNhMBWRyaMOv5zWSrthlf7G128qvIlpMT0YNY+n/FaOHE73uLrS/g7swl3/qH/BGFG2Hu4RlL48eb3lLKqTt2xKHdCs6Cd4RMfJPYnzgvI4BNrFUKsjkcu+WD4OO2A27Pq1n50cMchmcaXadJhGrOqH5YmHdOCj5NSHzJYrsW0HPlpuAx/ECMeIZYDh6RMqaFM2DXzdKX9NmmyqzJ3o/0lkk/N97gfVRLW5hA29yeAwaCViZNCP8iC9aO0q9fQojoa7NQnAtw==\",\"signatureVersion\":1}],\"signed\":{\"appId\":\"com.lge.test\",\"created\":\"20140509\",\"localizedAppNames\":{\"\":\"LG Remote App\",\"ko-KR\":\"\\ub9ac\\ubaa8\\ucee8 \\uc571\",\"zxx-XX\":\"\\u041b\\u0413 R\\u044d\\u043cot\\u044d A\\u041f\\u041f\"},\"localizedVendorNames\":{\"\":\"LG Electronics\"},\"permissions\":[\"TEST_SECURE\",\"CONTROL_INPUT_TEXT\",\"CONTROL_MOUSE_AND_KEYBOARD\",\"READ_INSTALLED_APPS\",\"READ_LGE_SDX\",\"READ_NOTIFICATIONS\",\"SEARCH\",\"WRITE_SETTINGS\",\"WRITE_NOTIFICATION_ALERT\",\"CONTROL_POWER\",\"READ_CURRENT_CHANNEL\",\"READ_RUNNING_APPS\",\"READ_UPDATE_INFO\",\"UPDATE_FROM_REMOTE_APP\",\"READ_LGE_TV_INPUT_EVENTS\",\"READ_TV_CURRENT_TIME\"],\"serial\":\"2f930e2d2cfe083771f68e4fe7bb07\",\"vendorId\":\"com.lge\"}},\"pairingType\":\"PROMPT\"}";

    @Nullable
    private static LgTvClient shared;

    private final String host;
    private final String name;
    private final Supplier<String> loadClientKey;
    private final Consumer<String> saveClientKey;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "FlingPC-LG-TV");
        thread.setDaemon(true);
        return thread;
    });

    // Only used on the executor thread.
    @Nullable
    private SimpleWebSocket ssap;
    private int nextId;
    /** Video on the TV, for the seeks. */
    @Nullable
    private String videoId;
    private long launchedAt;
    /** Increases with every seek, so only the last of several quick taps reopens the video. */
    private final java.util.concurrent.atomic.AtomicInteger seekToken = new java.util.concurrent.atomic.AtomicInteger();
    private boolean preferPlainPort;
    /** The TV refused the signed manifest the last time. */
    private boolean unsignedManifest;

    /** The TV did not accept the phone, or nobody answered the question on the TV. */
    static final class PairingRejectedException extends IOException {
        private static final long serialVersionUID = 1L;

        PairingRejectedException(String message) {
            super(message);
        }
    }

    /** Nothing answers on the ports of the TV: it is off, or the address is wrong. */
    static final class UnreachableException extends IOException {
        private static final long serialVersionUID = 1L;

        UnreachableException(String message, @Nullable Throwable cause) {
            super(message, cause);
        }
    }

    /** The TV answered with an error. The connection itself is fine. */
    private static final class TvErrorException extends IOException {
        private static final long serialVersionUID = 1L;

        TvErrorException(String message) {
            super(message);
        }
    }

    /** The TV refused the saved key, for example after a reset. */
    private static final class StaleKeyException extends IOException {
        private static final long serialVersionUID = 1L;
    }

    private interface Step {
        void run() throws Exception;
    }

    /**
     * @param loadClientKey Reads the key the TV gave, or an empty text.
     * @param saveClientKey Keeps the key the TV gives. Called on a background thread.
     */
    static synchronized LgTvClient get(String host, String name,
                                       Supplier<String> loadClientKey, Consumer<String> saveClientKey) {
        if (shared == null || !shared.host.equals(host)) {
            if (shared != null) shared.release();
            shared = new LgTvClient(host, name, loadClientKey, saveClientKey);
        }
        return shared;
    }

    private LgTvClient(String host, String name, Supplier<String> loadClientKey, Consumer<String> saveClientKey) {
        this.host = host;
        this.name = name;
        this.loadClientKey = loadClientKey;
        this.saveClientKey = saveClientKey;
    }

    /**
     * Opens the video in the YouTube app of the TV.
     *
     * @param onPrompt Runs on the main thread if the TV asks the user to accept the phone.
     */
    void play(String videoId, double seconds, boolean live, Runnable onPrompt, FlingToPcClient.Callback callback) {
        executor.execute(() -> {
            try {
                withReconnect(onPrompt, () -> launch(videoId, seconds, live));
                deliver(callback, new FlingToPcClient.Reply(null, name, null), null, null);
            } catch (Exception ex) {
                fail(callback, ex);
            }
        });
    }

    /** Opens the video at the second, closing YouTube first if it is in front. */
    private void launch(String id, double seconds, boolean live) throws Exception {
        if (YOUTUBE_APP.equals(foregroundApp())) {
            request("system.launcher/close", json("id", YOUTUBE_APP));
            Thread.sleep(RELAUNCH_DELAY_MS);
        }
        JSONObject params = json("contentTarget", contentTarget(id, seconds, live));
        request("system.launcher/launch", json("id", YOUTUBE_APP).put("params", params));
        videoId = id;
        launchedAt = System.currentTimeMillis();
    }

    /**
     * What the YouTube app of the TV opens: the same text YouTube receives when a phone casts.
     */
    static String contentTarget(String videoId, double seconds, boolean live) {
        final long start = (long) Math.floor(seconds);
        return "v=" + videoId + (!live && start >= 1 ? "&t=" + start : "");
    }

    // region RemoteTarget

    @Override
    public String getName() {
        return name;
    }

    @Override
    public boolean canSeekTo() {
        return true;
    }

    @Override
    public double getSkipSeconds() {
        return 10;
    }

    @Override
    public int getVolumeStep() {
        return 1;
    }

    @Override
    public void command(String command, @Nullable JSONObject extras, FlingToPcClient.Callback callback) {
        final int token = "seek".equals(command) ? seekToken.incrementAndGet() : 0;
        executor.execute(() -> {
            try {
                if (token != 0) {
                    // Wait for more taps. Only the last seek reopens the video.
                    Thread.sleep(SEEK_SETTLE_MS);
                    if (token == seekToken.get()) withReconnect(null, () -> seek(extras));
                } else {
                    withReconnect(null, () -> runCommand(command, extras));
                }
                JSONObject[] state = new JSONObject[1];
                withReconnect(null, () -> state[0] = status());
                deliver(callback, new FlingToPcClient.Reply(null, name, state[0]), null, null);
            } catch (Exception ex) {
                fail(callback, ex);
            }
        });
    }

    @Override
    public void release() {
        executor.execute(this::disconnect);
    }

    // endregion

    // region Commands

    private void seek(@Nullable JSONObject extras) throws Exception {
        if (videoId == null || extras == null) return;
        launch(videoId, Math.max(0, extras.optDouble("t", 0)), false);
    }

    private void runCommand(String command, @Nullable JSONObject extras) throws IOException, JSONException {
        switch (command) {
            case "pause" -> request("media.controls/pause", null);
            case "resume" -> request("media.controls/play", null);
            case "volume" -> {
                final int level = extras == null ? 0 : extras.optInt("level", 0);
                request("audio/setVolume", json("volume", Math.max(0, Math.min(100, level))));
            }
            case "close" -> {
                request("system.launcher/close", json("id", YOUTUBE_APP));
                launchedAt = 0;
            }
            default -> {
                // status.
            }
        }
    }

    /** See {@link RemoteTarget} for the keys. Leaves out the time, which the TV does not tell. */
    private JSONObject status() throws IOException, JSONException {
        JSONObject state = new JSONObject();
        // Right after a launch the TV can still report the previous app.
        final boolean open = YOUTUBE_APP.equals(foregroundApp())
                || System.currentTimeMillis() - launchedAt < LAUNCH_GRACE_MS;
        state.put("open", open);
        if (!open) return state;

        try {
            JSONArray apps = request("com.webos.media/getForegroundAppInfo", null).optJSONArray("foregroundAppInfo");
            for (int i = 0; apps != null && i < apps.length(); i++) {
                JSONObject app = apps.optJSONObject(i);
                if (app == null || !YOUTUBE_APP.equals(app.optString("appId"))) continue;
                final String playState = app.optString("playState");
                if ("playing".equals(playState)) state.put("playing", true);
                else if ("paused".equals(playState)) state.put("playing", false);
            }
        } catch (TvErrorException ex) {
            // Older TVs do not report the media state.
        }

        try {
            JSONObject audio = request("audio/getVolume", null);
            JSONObject status = audio.optJSONObject("volumeStatus");
            final int volume = status != null ? status.optInt("volume", -1) : audio.optInt("volume", -1);
            final boolean muted = status != null ? status.optBoolean("muteStatus") : audio.optBoolean("muted");
            // -1 when the sound goes to a device that keeps its own volume.
            if (volume >= 0) {
                state.put("volume", volume);
                state.put("muted", muted);
            }
        } catch (TvErrorException ex) {
            // The volume stays as the panel shows it.
        }
        return state;
    }

    private String foregroundApp() throws IOException, JSONException {
        return request("com.webos.applicationManager/getForegroundAppInfo", null).optString("appId");
    }

    // endregion

    // region Connection

    /**
     * Runs the step on an open connection. If a connection that was already open turns out to be
     * dead, for example because the TV went to sleep, connects again and runs it once more.
     */
    private void withReconnect(@Nullable Runnable onPrompt, Step step) throws Exception {
        final boolean wasOpen = ssap != null;
        try {
            ensureConnected(onPrompt);
            step.run();
        } catch (TvErrorException | PairingRejectedException | UnreachableException ex) {
            throw ex;
        } catch (IOException ex) {
            disconnect();
            if (!wasOpen) throw ex;
            ensureConnected(onPrompt);
            step.run();
        }
    }

    private void ensureConnected(@Nullable Runnable onPrompt) throws IOException, JSONException {
        if (ssap != null) return;
        connectSocket();
        try {
            register(onPrompt);
        } catch (StaleKeyException ex) {
            // Ask the TV again, as the first time.
            saveClientKey.accept("");
            disconnect();
            connectSocket();
            register(onPrompt);
        } catch (Exception ex) {
            // Rethrows the same checked types as the block above.
            disconnect();
            throw ex;
        }
    }

    private void connectSocket() throws UnreachableException {
        final String secure = "wss://" + host + ":3001/";
        final String plain = "ws://" + host + ":3000/";
        IOException last = null;
        // Newer TVs only accept wss, older ones only ws.
        for (String url : preferPlainPort ? new String[]{plain, secure} : new String[]{secure, plain}) {
            try {
                ssap = SimpleWebSocket.connect(url, CONNECT_TIMEOUT_MS);
                preferPlainPort = url.equals(plain);
                return;
            } catch (IOException ex) {
                last = ex;
            }
        }
        throw new UnreachableException("No answer from " + host, last);
    }

    /**
     * Registers the phone with the TV. Recent firmware rejects the signature of the manifest
     * ("blacklisted certificate"), and then accepts the same manifest without it.
     */
    private void register(@Nullable Runnable onPrompt) throws IOException, JSONException {
        final String clientKey = loadClientKey.get();
        final boolean withKey = clientKey != null && !clientKey.isEmpty();
        String error = registerOnce(!unsignedManifest, clientKey, onPrompt);
        if (error != null) {
            unsignedManifest = !unsignedManifest;
            Logger.printDebug(() -> "LG TV refused the registration, trying "
                    + (unsignedManifest ? "without" : "with") + " the signature");
            error = registerOnce(!unsignedManifest, clientKey, onPrompt);
        }
        if (error == null) return;
        if (withKey) throw new StaleKeyException();
        throw new PairingRejectedException(error);
    }

    /**
     * @return Null once registered, or the error the TV gave.
     */
    @Nullable
    private String registerOnce(boolean signed, @Nullable String clientKey, @Nullable Runnable onPrompt)
            throws IOException, JSONException {
        JSONObject payload = new JSONObject(REGISTRATION);
        if (!signed) {
            JSONObject manifest = payload.getJSONObject("manifest");
            manifest.remove("signatures");
            JSONObject signedPart = (JSONObject) manifest.remove("signed");
            JSONArray permissions = manifest.getJSONArray("permissions");
            JSONArray signedPermissions = signedPart.getJSONArray("permissions");
            java.util.TreeSet<String> all = new java.util.TreeSet<>();
            for (int i = 0; i < permissions.length(); i++) all.add(permissions.getString(i));
            for (int i = 0; i < signedPermissions.length(); i++) all.add(signedPermissions.getString(i));
            manifest.put("permissions", new JSONArray(all));
        }
        if (clientKey != null && !clientKey.isEmpty()) payload.put("client-key", clientKey);
        final String id = "register_" + nextId++;
        send(new JSONObject().put("type", "register").put("id", id).put("payload", payload));

        long deadline = System.currentTimeMillis() + REQUEST_TIMEOUT_MS;
        while (true) {
            JSONObject message;
            try {
                message = receive(deadline);
            } catch (SocketTimeoutException ex) {
                throw new PairingRejectedException("No answer to the request on the TV");
            }
            if (!id.equals(message.optString("id"))) continue;

            final String type = message.optString("type");
            JSONObject answer = message.optJSONObject("payload");
            if ("response".equals(type) && answer != null && "PROMPT".equals(answer.optString("pairingType"))) {
                deadline = System.currentTimeMillis() + PAIRING_TIMEOUT_MS;
                if (onPrompt != null) Utils.runOnMainThread(onPrompt);
            } else if ("registered".equals(type)) {
                final String newKey = answer == null ? "" : answer.optString("client-key");
                if (!newKey.isEmpty() && !newKey.equals(clientKey)) saveClientKey.accept(newKey);
                return null;
            } else if ("error".equals(type)) {
                return message.optString("error", "Rejected");
            }
        }
    }

    private JSONObject request(String uri, @Nullable JSONObject payload) throws IOException, JSONException {
        if (ssap == null) throw new IOException("Not connected");
        final String id = "request_" + nextId++;
        JSONObject message = new JSONObject().put("type", "request").put("id", id).put("uri", "ssap://" + uri);
        if (payload != null) message.put("payload", payload);
        send(message);

        final long deadline = System.currentTimeMillis() + REQUEST_TIMEOUT_MS;
        while (true) {
            JSONObject reply = receive(deadline);
            if (!id.equals(reply.optString("id"))) continue; // An event or a late answer.
            if ("error".equals(reply.optString("type"))) {
                throw new TvErrorException(uri + ": " + reply.optString("error"));
            }
            JSONObject answer = reply.optJSONObject("payload");
            if (answer == null) answer = new JSONObject();
            if (!answer.optBoolean("returnValue", true)) {
                throw new TvErrorException(uri + ": " + answer.optString("errorText", "failed"));
            }
            return answer;
        }
    }

    private void send(JSONObject message) throws IOException {
        if (ssap == null) throw new IOException("Not connected");
        ssap.sendText(message.toString());
    }

    private JSONObject receive(long deadline) throws IOException {
        while (true) {
            final long left = deadline - System.currentTimeMillis();
            if (left <= 0) throw new SocketTimeoutException("No answer from the TV");
            if (ssap == null) throw new IOException("Not connected");
            final String text = ssap.receiveText((int) left);
            try {
                return new JSONObject(text);
            } catch (JSONException ex) {
                // Not a message of this protocol.
            }
        }
    }

    private void disconnect() {
        if (ssap != null) {
            ssap.close();
            ssap = null;
        }
    }

    // endregion

    private void fail(FlingToPcClient.Callback callback, Exception ex) {
        Logger.printInfo(() -> "LG TV: " + ex, ex);
        if (ex instanceof PairingRejectedException) {
            deliver(callback, null, FlingToPcClient.Failure.BAD_KEY, ex.getMessage());
        } else if (ex instanceof UnreachableException) {
            deliver(callback, null, FlingToPcClient.Failure.NOT_FOUND, ex.getMessage());
        } else {
            deliver(callback, null, FlingToPcClient.Failure.NETWORK,
                    ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
        }
    }

    private static void deliver(FlingToPcClient.Callback callback, @Nullable FlingToPcClient.Reply reply,
                                @Nullable FlingToPcClient.Failure failure, @Nullable String detail) {
        Utils.runOnMainThread(() -> callback.onResult(reply, failure, detail));
    }

    private static JSONObject json(String key, Object value) throws JSONException {
        return new JSONObject().put(key, value);
    }
}
