package app.morphe.extension.youtube.swipecontrols.flingtopc;

import androidx.annotation.Nullable;

import org.json.JSONObject;

import java.net.InetSocketAddress;

/**
 * Where the video plays: the computer running FlingPC or an LG TV. The panel of
 * {@link FlingToPcRemote} talks to either through this interface.
 * <p>
 * Commands, with the arguments in extras: status, pause, resume, seek (t, seconds),
 * seek_rel (d, seconds), volume (level, 0 to 100) and close. Every answer carries the state
 * the target knows: open, playing, buffering, t, duration, volume, muted. A key the target
 * cannot know is left out.
 */
interface RemoteTarget {

    /** Shown in the panel, for example the name of the computer. */
    String getName();

    /** Whether the target knows the time of the video and can jump to any time. */
    boolean canSeekTo();

    /** Seconds moved by the back and forward buttons. */
    double getSkipSeconds();

    /** Volume change of one press of a volume key of the phone, out of 100. */
    int getVolumeStep();

    /** Runs a command. The callback runs on the main thread. */
    void command(String command, @Nullable JSONObject extras, FlingToPcClient.Callback callback);

    /** The panel is gone. Runs after the commands already sent. */
    void release();

    /** The computer running FlingPC. */
    final class Pc implements RemoteTarget {
        private final InetSocketAddress address;
        private final String name;
        private final String key;

        Pc(FlingToPcClient.Reply reply, String key) {
            this.address = reply.address;
            this.name = reply.name;
            this.key = key;
        }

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
            return 5;
        }

        @Override
        public void command(String command, @Nullable JSONObject extras, FlingToPcClient.Callback callback) {
            FlingToPcClient.command(address, key, command, extras, callback);
        }

        @Override
        public void release() {
            // Each command is a datagram of its own, there is nothing to close.
        }
    }
}
