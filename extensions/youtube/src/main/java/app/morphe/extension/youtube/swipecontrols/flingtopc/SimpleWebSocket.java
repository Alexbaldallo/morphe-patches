package app.morphe.extension.youtube.swipecontrols.flingtopc;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Base64;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * The few parts of a WebSocket client that the LG TV needs: text messages, ping and close.
 * <p>
 * The app has no WebSocket library this code can rely on. A wss address accepts any
 * certificate, because LG TVs use a self-signed one. It is only used for the TV on the
 * local network that the user entered in the settings.
 */
final class SimpleWebSocket implements Closeable {

    private static final String ACCEPT_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MAX_MESSAGE_BYTES = 1 << 20;
    private static final SecureRandom random = new SecureRandom();

    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;

    private SimpleWebSocket(Socket socket, DataInputStream in, OutputStream out) {
        this.socket = socket;
        this.in = in;
        this.out = out;
    }

    /**
     * @param url ws://host:port/path or wss://host:port/path.
     */
    static SimpleWebSocket connect(String url, int timeoutMs) throws IOException {
        final URI uri = URI.create(url);
        final boolean secure = "wss".equalsIgnoreCase(uri.getScheme());
        final String host = uri.getHost();
        final int port = uri.getPort() > 0 ? uri.getPort() : (secure ? 443 : 80);
        final String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();

        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            socket.setSoTimeout(timeoutMs);
            socket.setTcpNoDelay(true);
            if (secure) {
                SSLSocket ssl = (SSLSocket) trustAllContext().getSocketFactory()
                        .createSocket(socket, host, port, true);
                ssl.startHandshake();
                socket = ssl;
            }

            byte[] keyBytes = new byte[16];
            random.nextBytes(keyBytes);
            final String key = Base64.getEncoder().encodeToString(keyBytes);
            final String request = "GET " + path + " HTTP/1.1\r\n"
                    + "Host: " + host + ":" + port + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + key + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n";
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            final String headers = readHeaders(in);
            final String statusLine = headers.substring(0, Math.max(0, headers.indexOf('\r')));
            if (!statusLine.contains(" 101")) {
                throw new IOException("WebSocket refused: " + statusLine);
            }
            if (!headers.toLowerCase().contains("sec-websocket-accept: " + expectedAccept(key).toLowerCase())) {
                throw new IOException("WebSocket answer without a valid accept header");
            }
            return new SimpleWebSocket(socket, in, out);
        } catch (IOException | RuntimeException ex) {
            closeQuietly(socket);
            throw ex;
        }
    }

    void sendText(String text) throws IOException {
        sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * @return The next text message. Answers pings on the way.
     * @throws java.net.SocketTimeoutException If nothing arrives in time.
     */
    String receiveText(int timeoutMs) throws IOException {
        socket.setSoTimeout(timeoutMs);
        ByteArrayOutputStream message = new ByteArrayOutputStream();
        boolean inMessage = false;

        while (true) {
            final int first = in.readUnsignedByte();
            final int second = in.readUnsignedByte();
            final boolean fin = (first & 0x80) != 0;
            final int opcode = first & 0x0F;
            long length = second & 0x7F;
            if (length == 126) {
                length = in.readUnsignedShort();
            } else if (length == 127) {
                length = in.readLong();
            }
            if (length < 0 || length > MAX_MESSAGE_BYTES) {
                throw new IOException("WebSocket frame too large: " + length);
            }
            byte[] mask = null;
            if ((second & 0x80) != 0) {
                mask = new byte[4];
                in.readFully(mask);
            }
            byte[] payload = new byte[(int) length];
            in.readFully(payload);
            if (mask != null) {
                for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
            }

            switch (opcode) {
                case 0x8 -> throw new EOFException("WebSocket closed by the TV");
                case 0x9 -> sendFrame(0xA, payload);
                case 0xA -> {
                    // Answer to a ping we did not send.
                }
                case 0x1, 0x2 -> {
                    message.reset();
                    message.write(payload);
                    inMessage = !fin;
                    if (fin && opcode == 0x1) return message.toString("UTF-8");
                }
                case 0x0 -> {
                    if (!inMessage) throw new IOException("WebSocket continuation without a message");
                    message.write(payload);
                    if (message.size() > MAX_MESSAGE_BYTES) throw new IOException("WebSocket message too large");
                    if (fin) return message.toString("UTF-8");
                }
                default -> throw new IOException("Unknown WebSocket opcode " + opcode);
            }
        }
    }

    @Override
    public void close() {
        try {
            sendFrame(0x8, new byte[0]);
        } catch (IOException ignored) {
            // Already gone.
        }
        closeQuietly(socket);
    }

    private synchronized void sendFrame(int opcode, byte[] payload) throws IOException {
        ByteArrayOutputStream frame = new ByteArrayOutputStream(payload.length + 14);
        frame.write(0x80 | opcode);
        // Frames sent by a client are always masked.
        if (payload.length < 126) {
            frame.write(0x80 | payload.length);
        } else if (payload.length <= 0xFFFF) {
            frame.write(0x80 | 126);
            frame.write(payload.length >>> 8);
            frame.write(payload.length & 0xFF);
        } else {
            frame.write(0x80 | 127);
            for (int shift = 56; shift >= 0; shift -= 8) {
                frame.write((int) (((long) payload.length >>> shift) & 0xFF));
            }
        }
        byte[] mask = new byte[4];
        random.nextBytes(mask);
        frame.write(mask);
        for (int i = 0; i < payload.length; i++) {
            frame.write(payload[i] ^ mask[i & 3]);
        }
        out.write(frame.toByteArray());
        out.flush();
    }

    private static String readHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream headers = new ByteArrayOutputStream();
        int matched = 0;
        while (matched < 4) {
            final int b = in.read();
            if (b < 0) throw new EOFException("Connection closed during the WebSocket handshake");
            headers.write(b);
            if (headers.size() > 16384) throw new IOException("WebSocket handshake too large");
            matched = (b == (matched % 2 == 0 ? '\r' : '\n')) ? matched + 1 : (b == '\r' ? 1 : 0);
        }
        return headers.toString("ISO-8859-1");
    }

    private static String expectedAccept(String key) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            return Base64.getEncoder().encodeToString(
                    sha1.digest((key + ACCEPT_GUID).getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static SSLContext trustAllContext() throws IOException {
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            }}, random);
            return context;
        } catch (Exception ex) {
            throw new IOException("TLS is not available", ex);
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Nothing to do.
        }
    }
}
