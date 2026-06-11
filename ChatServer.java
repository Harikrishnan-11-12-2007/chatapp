import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.time.format.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.Base64;

/**
 * ChatServer — WebSocket-based, single-file, no external dependencies.
 *
 * Features:
 *  - WebSocket handshake (RFC 6455)
 *  - Password-based login  (credentials in users.properties)
 *  - Message history       (last 50 messages replayed to new joiners)
 *  - Multi-client broadcast + private messaging (/msg)
 *  - /list, /quit commands
 *
 * Compile:  javac ChatServer.java
 * Run:      java ChatServer [port]          (default port 8080)
 *
 * users.properties format:
 *   hari=secret123
 *   alice=pass456
 */
public class ChatServer {

    static final int    DEFAULT_PORT = 8080;
    static final int    HISTORY_SIZE = 50;
    static final String USERS_FILE   = "users.properties";
    static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("HH:mm");

    static final Map<String, String>     credentials = new ConcurrentHashMap<>();
    static final Map<String, ClientConn> online      = new ConcurrentHashMap<>();
    static final Deque<String>           history     = new ArrayDeque<>();

    public static void main(String[] args) throws Exception {
        int port = (args.length > 0) ? Integer.parseInt(args[0]) : DEFAULT_PORT;
        loadCredentials();
        System.out.println("=== ChatServer on port " + port + " ===");
        System.out.println("Accounts: " + credentials.keySet());
        try (ServerSocket ss = new ServerSocket(port)) {
            ss.setReuseAddress(true);
            while (true) {
                Socket s = ss.accept();
                s.setTcpNoDelay(true);
                new Thread(new ClientConn(s)).start();
            }
        }
    }

    static void loadCredentials() throws IOException {
        File f = new File(USERS_FILE);
        if (!f.exists()) {
            try (PrintWriter pw = new PrintWriter(f)) {
                pw.println("# username=password");
                pw.println("hari=secret123");
                pw.println("alice=pass456");
                pw.println("bob=hello789");
            }
            System.out.println("[INFO] Created default " + USERS_FILE);
        }
        try (BufferedReader br = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int eq = line.indexOf('=');
                if (eq > 0) credentials.put(line.substring(0, eq).trim(),
                                             line.substring(eq + 1).trim());
            }
        }
    }

    static void broadcast(String jsonMsg) {
        addToHistory(jsonMsg);
        for (ClientConn c : online.values()) c.send(jsonMsg);
    }

    static void addToHistory(String msg) {
        synchronized (history) {
            history.addLast(msg);
            if (history.size() > HISTORY_SIZE) history.removeFirst();
        }
    }

    static String now() { return LocalTime.now().format(TIME_FMT); }

    static String json(String type, String from, String text) {
        return "{\"type\":\"" + type + "\","
             + "\"from\":\"" + esc(from) + "\","
             + "\"text\":\"" + esc(text) + "\","
             + "\"time\":\"" + now() + "\"}";
    }

    static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "");
    }

    static byte[] encodeFrame(String text) throws IOException {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        buf.write(0x81);
        int len = payload.length;
        if (len <= 125) {
            buf.write(len);
        } else if (len <= 65535) {
            buf.write(126);
            buf.write((len >> 8) & 0xFF);
            buf.write(len & 0xFF);
        } else {
            buf.write(127);
            for (int i = 7; i >= 0; i--) buf.write((int)((len >> (8*i)) & 0xFF));
        }
        buf.write(payload);
        return buf.toByteArray();
    }

    static String decodeFrame(InputStream is) throws IOException {
        int b0 = is.read(); if (b0 < 0) return null;
        int b1 = is.read(); if (b1 < 0) return null;
        boolean masked  = (b1 & 0x80) != 0;
        int     payLen  = b1 & 0x7F;
        if (payLen == 126) {
            payLen = ((is.read() & 0xFF) << 8) | (is.read() & 0xFF);
        } else if (payLen == 127) {
            payLen = 0;
            for (int i = 0; i < 8; i++) payLen = (payLen << 8) | (is.read() & 0xFF);
        }
        byte[] mask = new byte[4];
        if (masked) { if (is.read(mask) < 4) return null; }
        byte[] data = new byte[payLen];
        int read = 0;
        while (read < payLen) {
            int r = is.read(data, read, payLen - read);
            if (r < 0) return null;
            read += r;
        }
        if (masked) for (int i = 0; i < data.length; i++) data[i] ^= mask[i % 4];
        if ((b0 & 0x0F) == 8) return null; // close frame
        return new String(data, StandardCharsets.UTF_8);
    }

    static class ClientConn implements Runnable {
        final Socket socket;
        String username;
        OutputStream out;

        ClientConn(Socket s) { this.socket = s; }

        void send(String json) {
            try {
                synchronized (out) { out.write(encodeFrame(json)); out.flush(); }
            } catch (IOException ignored) {}
        }

        @Override
        public void run() {
            try (socket) {
                InputStream is = socket.getInputStream();
                out = socket.getOutputStream();
                if (!doHandshake(is, out)) return;

                send(json("system", "server", "AUTH_REQUIRED"));
                String authFrame = decodeFrame(is);
                if (authFrame == null) return;

                String[] parts = authFrame.trim().split(" ", 3);
                if (parts.length < 3 || !parts[0].equals("LOGIN")) {
                    send(json("system", "server", "AUTH_FAIL:Bad format. Use LOGIN user pass"));
                    return;
                }
                String user = parts[1].trim();
                String pass = parts[2].trim();

                if (!credentials.containsKey(user)) {
                    send(json("system", "server", "AUTH_FAIL:User not found"));
                    return;
                }
                if (!credentials.get(user).equals(pass)) {
                    send(json("system", "server", "AUTH_FAIL:Wrong password"));
                    return;
                }
                if (online.containsKey(user)) {
                    send(json("system", "server", "AUTH_FAIL:Already logged in elsewhere"));
                    return;
                }

                username = user;
                online.put(username, this);
                send(json("system", "server", "AUTH_OK:" + username));

                synchronized (history) {
                    for (String h : history) send(h);
                }

                broadcast(json("join", username, username + " joined the chat"));
                sendUserList();
                System.out.println("[" + now() + "] " + username + " connected from "
                        + socket.getInetAddress().getHostAddress());

                String frame;
                while ((frame = decodeFrame(is)) != null) {
                    frame = frame.trim();
                    if (frame.isEmpty()) continue;

                    if (frame.equalsIgnoreCase("/quit")) {
                        send(json("system", "server", "BYE"));
                        break;
                    } else if (frame.equalsIgnoreCase("/list")) {
                        send(json("system", "server",
                                "Online: " + String.join(", ", online.keySet())));
                    } else if (frame.startsWith("/msg ")) {
                        String[] pm = frame.split(" ", 3);
                        if (pm.length < 3) {
                            send(json("system", "server", "Usage: /msg <user> <text>"));
                        } else {
                            ClientConn target = online.get(pm[1]);
                            if (target == null) {
                                send(json("system", "server", "User not found: " + pm[1]));
                            } else {
                                String pmJson = json("pm", username, pm[2]);
                                target.send(pmJson);
                                send(pmJson);
                            }
                        }
                    } else {
                        broadcast(json("message", username, frame));
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (username != null) {
                    online.remove(username);
                    broadcast(json("leave", username, username + " left the chat"));
                    sendUserList();
                    System.out.println("[" + now() + "] " + username + " disconnected.");
                }
            }
        }

        void sendUserList() {
            String users = String.join(",", online.keySet());
            for (ClientConn c : online.values())
                c.send(json("userlist", "server", users));
        }

        boolean doHandshake(InputStream is, OutputStream os) throws Exception {
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(is, StandardCharsets.UTF_8));
            Map<String, String> headers = new LinkedHashMap<>();
            String line;
            while ((line = br.readLine()) != null && !line.isEmpty()) {
                if (line.contains(":")) {
                    int c = line.indexOf(':');
                    headers.put(line.substring(0, c).trim().toLowerCase(),
                                line.substring(c + 1).trim());
                }
            }
            String key = headers.get("sec-websocket-key");
            if (key == null) return false;
            String accept = Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-1")
                    .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                    .getBytes(StandardCharsets.ISO_8859_1)));
            String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Connection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
            os.write(resp.getBytes(StandardCharsets.ISO_8859_1));
            os.flush();
            return true;
        }
    }
}