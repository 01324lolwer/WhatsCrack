import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;

public class MultiClientChatServer {

    // ── CONFIG ────────────────────────────────────────────────────────────
    private static final int    PORT       = 60000;
    private static final int    WS_PORT    = 60001;
    private static final int    HISTORY_PER_ROOM = 200;
    private static final String DB_PATH    = "ChatServer.db";

    // ── RUNTIME STATE ─────────────────────────────────────────────────────
    // roomId -> set of connected handlers (package-private so ClientHandler can access)
    // Shared client interface for TCP and WebSocket clients
    interface IClient {
        void send(String msg);
        String getUsername();
    }

    static final Map<Integer, Set<IClient>> roomClients =
            new ConcurrentHashMap<>();

    // Pending image uploads: imageId -> upload state
    static final Map<String, ImageUpload> uploads = new ConcurrentHashMap<>();

    // ── DB CONNECTION ─────────────────────────────────────────────────────
    private static Connection db;

    // ── MAIN ──────────────────────────────────────────────────────────────
    public static void main(String[] args) {
        try {
            initDb();
            // Seed a default room if none exist
            if (getAllRooms().isEmpty()) {
                createRoom("Allgemein", "admin");
                System.out.println("[DB] Standardraum 'Allgemein' erstellt.");
            }
        } catch (Exception e) {
            System.err.println("DB-Fehler beim Start: " + e.getMessage());
            System.exit(1);
        }

        // Console command thread
        new Thread(MultiClientChatServer::consoleLoop, "console").start();

        System.out.println("WhatsCrack-Server läuft auf Port " + PORT + " (TCP) und " + WS_PORT + " (WebSocket) ...");
        System.out.println("  Befehle: addroom <n>, listrooms, listusers, stop");

        // Start WebSocket server
        WsChatServer wsServer = new WsChatServer(WS_PORT);
        wsServer.start();

        try (ServerSocket ss = new ServerSocket(PORT)) {
            while (true) {
                Socket sock = ss.accept();
                ClientHandler ch = new ClientHandler(sock);
                new Thread(ch, "client-" + sock.getInetAddress()).start();
            }
        } catch (IOException e) {
            System.err.println("Server-Fehler: " + e.getMessage());
        }
    }

    // ── DATABASE INIT ─────────────────────────────────────────────────────
    static void initDb() throws Exception {
        Class.forName("org.sqlite.JDBC");
        db = DriverManager.getConnection("jdbc:sqlite:" + DB_PATH);
        db.setAutoCommit(true);
        try (Statement st = db.createStatement()) {
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS users (
                    id       INTEGER PRIMARY KEY AUTOINCREMENT,
                    username TEXT    UNIQUE NOT NULL,
                    password TEXT    NOT NULL,
                    role     TEXT    NOT NULL DEFAULT 'USER'
                )""");
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS rooms (
                    id          INTEGER PRIMARY KEY AUTOINCREMENT,
                    name        TEXT    UNIQUE NOT NULL,
                    created_by  TEXT    NOT NULL
                )""");
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS messages (
                    id        INTEGER PRIMARY KEY AUTOINCREMENT,
                    room_id   INTEGER NOT NULL,
                    sender    TEXT    NOT NULL,
                    type      TEXT    NOT NULL DEFAULT 'TEXT',
                    payload   TEXT    NOT NULL,
                    filename  TEXT,
                    sent_at   TEXT    NOT NULL DEFAULT (datetime('now')),
                    FOREIGN KEY(room_id) REFERENCES rooms(id) ON DELETE CASCADE
                )""");
        }
        System.out.println("[DB] Datenbank geöffnet: " + DB_PATH);
    }

    // ── USER QUERIES ──────────────────────────────────────────────────────
    static boolean userExists(String username) {
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT 1 FROM users WHERE username=?")) {
            ps.setString(1, username);
            return ps.executeQuery().next();
        } catch (SQLException e) { return false; }
    }

    static boolean registerUser(String username, String password) {
        if (userExists(username)) return false;
        try (PreparedStatement ps = db.prepareStatement(
                "INSERT INTO users(username,password,role) VALUES(?,?,?)")) {
            ps.setString(1, username);
            ps.setString(2, password);
            // First registered user becomes ADMIN
            String role = hasAnyAdmin() ? "USER" : "ADMIN";
            ps.setString(3, role);
            ps.executeUpdate();
            return true;
        } catch (SQLException e) { return false; }
    }

    static boolean checkLogin(String username, String password) {
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT 1 FROM users WHERE username=? AND password=?")) {
            ps.setString(1, username);
            ps.setString(2, password);
            return ps.executeQuery().next();
        } catch (SQLException e) { return false; }
    }

    static String getRole(String username) {
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT role FROM users WHERE username=?")) {
            ps.setString(1, username);
            ResultSet rs = ps.executeQuery();
            return rs.next() ? rs.getString(1) : "USER";
        } catch (SQLException e) { return "USER"; }
    }

    static boolean hasAnyAdmin() {
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT 1 FROM users WHERE role='ADMIN' LIMIT 1")) {
            return ps.executeQuery().next();
        } catch (SQLException e) { return false; }
    }

    static List<String> getAllUsernames() {
        List<String> list = new ArrayList<>();
        try (Statement st = db.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT username, role FROM users ORDER BY username")) {
            while (rs.next()) list.add(rs.getString(1) + " [" + rs.getString(2) + "]");
        } catch (SQLException ignored) {}
        return list;
    }

    // ── ROOM QUERIES ──────────────────────────────────────────────────────
    record Room(int id, String name, String createdBy) {}

    static List<Room> getAllRooms() {
        List<Room> list = new ArrayList<>();
        try (Statement st = db.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT id,name,created_by FROM rooms ORDER BY name")) {
            while (rs.next())
                list.add(new Room(rs.getInt(1), rs.getString(2), rs.getString(3)));
        } catch (SQLException ignored) {}
        return list;
    }

    static Room getRoomById(int id) {
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT id,name,created_by FROM rooms WHERE id=?")) {
            ps.setInt(1, id);
            ResultSet rs = ps.executeQuery();
            if (rs.next()) return new Room(rs.getInt(1), rs.getString(2), rs.getString(3));
        } catch (SQLException ignored) {}
        return null;
    }

    static Room createRoom(String name, String createdBy) {
        try (PreparedStatement ps = db.prepareStatement(
                "INSERT INTO rooms(name,created_by) VALUES(?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, name);
            ps.setString(2, createdBy);
            ps.executeUpdate();
            ResultSet keys = ps.getGeneratedKeys();
            if (keys.next()) return new Room(keys.getInt(1), name, createdBy);
        } catch (SQLException e) {
            System.err.println("createRoom: " + e.getMessage());
        }
        return null;
    }

    static boolean deleteRoom(int id) {
        try (PreparedStatement ps = db.prepareStatement(
                "DELETE FROM rooms WHERE id=?")) {
            ps.setInt(1, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) { return false; }
    }

    // ── MESSAGE QUERIES ───────────────────────────────────────────────────
    static void saveMessage(int roomId, String sender, String type,
                            String payload, String filename) {
        try (PreparedStatement ps = db.prepareStatement(
                "INSERT INTO messages(room_id,sender,type,payload,filename) VALUES(?,?,?,?,?)")) {
            ps.setInt(1, roomId);
            ps.setString(2, sender);
            ps.setString(3, type);
            ps.setString(4, payload);
            ps.setString(5, filename);
            ps.executeUpdate();
        } catch (SQLException e) {
            System.err.println("saveMessage: " + e.getMessage());
        }
    }

    // Returns last N messages as protocol lines ready to send
    static List<String> getHistory(int roomId) {
        List<String> lines = new ArrayList<>();
        try (PreparedStatement ps = db.prepareStatement("""
                SELECT sender, type, payload, filename
                FROM (
                    SELECT sender,type,payload,filename,sent_at
                    FROM messages WHERE room_id=?
                    ORDER BY sent_at DESC LIMIT ?
                ) ORDER BY sent_at ASC""")) {
            ps.setInt(1, roomId);
            ps.setInt(2, HISTORY_PER_ROOM);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                String sender   = rs.getString("sender");
                String type     = rs.getString("type");
                String payload  = rs.getString("payload");
                String filename = rs.getString("filename");
                if ("IMAGE".equals(type)) {
                    lines.add("::IMAGE::" + sender + "::" + filename + "::" + payload);
                } else {
                    lines.add(sender + ": " + payload);
                }
            }
        } catch (SQLException e) {
            System.err.println("getHistory: " + e.getMessage());
        }
        return lines;
    }

    // ── BROADCAST HELPERS ─────────────────────────────────────────────────
    static void broadcastRoom(int roomId, String msg, IClient exclude) {
        Set<IClient> clients = roomClients.get(roomId);
        if (clients == null) return;
        synchronized (clients) {
            for (IClient c : clients)
                if (c != exclude) c.send(msg);
        }
    }

    static void broadcastRoomAll(int roomId, String msg) {
        broadcastRoom(roomId, msg, null);
    }

    static void broadcastUsers(int roomId) {
        Set<IClient> clients = roomClients.get(roomId);
        if (clients == null) return;
        List<String> names;
        synchronized (clients) {
            names = clients.stream()
                    .map(IClient::getUsername)
                    .filter(n -> n != null && !n.isBlank())
                    .sorted(String::compareToIgnoreCase)
                    .toList();
        }
        String msg = "::USERS::" + String.join(",", names);
        broadcastRoomAll(roomId, msg);
    }

    // ── IMAGE PROTOCOL ────────────────────────────────────────────────────
    static boolean handleImageProtocol(String sender, int roomId,
                                       String line, IClient source) {
        if (line.startsWith("::IBEGIN::")) {
            String[] p = line.substring("::IBEGIN::".length()).split("::", 3);
            if (p.length != 3) return true;
            int total;
            try { total = Integer.parseInt(p[1].trim()); } catch (NumberFormatException e) { return true; }
            uploads.put(p[2].trim(), new ImageUpload(p[0].trim(), total));
            return true;
        }
        if (line.startsWith("::ICHUNK::")) {
            String[] p = line.substring("::ICHUNK::".length()).split("::", 3);
            if (p.length != 3) return true;
            ImageUpload up = uploads.get(p[0].trim());
            if (up == null) return true;
            int seq; try { seq = Integer.parseInt(p[1].trim()); } catch (NumberFormatException e) { return true; }
            up.addChunk(seq, p[2]);
            return true;
        }
        if (line.startsWith("::IEND::")) {
            String imageId = line.substring("::IEND::".length()).trim();
            ImageUpload up = uploads.remove(imageId);
            if (up == null) return true;
            String b64 = up.build();
            if (b64 == null) return true;

            saveMessage(roomId, sender, "IMAGE", b64, up.filename);

            String outbound = "::IMAGE::" + sender + "::" + up.filename + "::" + b64;
            broadcastRoom(roomId, outbound, source);
            return true;
        }
        return false;
    }

    // ── IMAGE UPLOAD STATE ────────────────────────────────────────────────
    static class ImageUpload {
        final String filename;
        final int totalLen;
        final Map<Integer, String> pieces = new TreeMap<>();
        int received = 0;

        ImageUpload(String filename, int totalLen) {
            this.filename = filename;
            this.totalLen = totalLen;
        }

        void addChunk(int seq, String piece) {
            if (piece == null) return;
            if (!pieces.containsKey(seq)) { pieces.put(seq, piece); received += piece.length(); }
        }

        String build() {
            StringBuilder sb = new StringBuilder(received);
            for (String p : pieces.values()) sb.append(p);
            return sb.toString();
        }
    }

    // ── CONSOLE COMMANDS ──────────────────────────────────────────────────
    static void consoleLoop() {
        try (Scanner sc = new Scanner(System.in)) {
        while (sc.hasNextLine()) {
            String line = sc.nextLine().trim();
            if (line.isEmpty()) continue;
            String[] parts = line.split("\s+", 2);
            switch (parts[0].toLowerCase()) {
                case "addroom" -> {
                    if (parts.length < 2) { System.out.println("Nutzung: addroom <name>"); break; }
                    Room r = createRoom(parts[1], "server");
                    if (r != null) System.out.println("Raum erstellt: [" + r.id() + "] " + r.name());
                    else System.out.println("Fehler (Name bereits vergeben?)");
                }
                case "listrooms" -> getAllRooms().forEach(r ->
                        System.out.printf("  [%d] %s%n", r.id(), r.name()));
                case "listusers" -> getAllUsernames().forEach(u -> System.out.println("  " + u));
                case "stop" -> { System.out.println("Server wird beendet."); System.exit(0); }
                default -> System.out.println("Unbekannter Befehl. (addroom / listrooms / listusers / stop)");
            }
        }
        } // end try-with-resources
    }

    // ── REMOVE CLIENT ─────────────────────────────────────────────────────
    static void removeClient(IClient ch, int roomId) {
        Set<IClient> clients = roomClients.get(roomId);
        if (clients != null) {
            clients.remove(ch);
            broadcastUsers(roomId);
        }
    }
}

// ═════════════════════════════════════════════════════════════════════════
// CLIENT HANDLER
// ═════════════════════════════════════════════════════════════════════════
class ClientHandler implements Runnable, MultiClientChatServer.IClient {

    private final Socket socket;
    private PrintWriter out;
    private String username = null;
    private int currentRoomId = -1;

    ClientHandler(Socket socket) { this.socket = socket; }

    @Override public String getUsername() { return username; }
    @Override public void send(String msg) { if (out != null) out.println(msg); }

    @Override
    public void run() {
        try (BufferedReader in = new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {

            out = new PrintWriter(
                    new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);

            // ── AUTH PHASE ────────────────────────────────────────────────
            send("::HELLO::");   // signal client we're ready

            boolean authed = false;
            while (!authed) {
                String line = in.readLine();
                if (line == null) return;
                line = line.strip();

                if (line.startsWith("::REGISTER::")) {
                    // ::REGISTER::username::password
                    String[] p = line.substring("::REGISTER::".length()).split("::", 2);
                    if (p.length < 2 || p[0].isBlank() || p[1].isBlank()) {
                        send("::AUTH_ERR::Ungültige Eingabe");
                        continue;
                    }
                    String u = p[0].trim(), pw = p[1];
                    if (MultiClientChatServer.userExists(u)) {
                        send("::AUTH_ERR::Benutzername bereits vergeben");
                    } else {
                        MultiClientChatServer.registerUser(u, pw);
                        send("::AUTH_OK::" + u + "::" + MultiClientChatServer.getRole(u));
                        username = u;
                        authed = true;
                        System.out.println("[Auth] Registriert: " + u);
                    }

                } else if (line.startsWith("::LOGIN::")) {
                    // ::LOGIN::username::password
                    String[] p = line.substring("::LOGIN::".length()).split("::", 2);
                    if (p.length < 2) { send("::AUTH_ERR::Ungültige Eingabe"); continue; }
                    String u = p[0].trim(), pw = p[1];
                    if (MultiClientChatServer.checkLogin(u, pw)) {
                        send("::AUTH_OK::" + u + "::" + MultiClientChatServer.getRole(u));
                        username = u;
                        authed = true;
                        System.out.println("[Auth] Eingeloggt: " + u);
                    } else {
                        send("::AUTH_ERR::Falscher Benutzername oder Passwort");
                    }
                } else {
                    send("::AUTH_ERR::Bitte zuerst einloggen oder registrieren");
                }
            }

            // ── ROOM SELECTION PHASE ──────────────────────────────────────
            sendRoomList();

            boolean inRoom = false;
            while (!inRoom) {
                String line = in.readLine();
                if (line == null) return;
                line = line.strip();

                if (line.startsWith("::JOIN::")) {
                    int roomId;
                    try { roomId = Integer.parseInt(line.substring("::JOIN::".length()).trim()); }
                    catch (NumberFormatException e) { send("::ROOM_ERR::Ungültige Raum-ID"); continue; }

                    MultiClientChatServer.Room room = MultiClientChatServer.getRoomById(roomId);
                    if (room == null) { send("::ROOM_ERR::Raum nicht gefunden"); continue; }

                    currentRoomId = roomId;
                    MultiClientChatServer.roomClients
                            .computeIfAbsent(roomId, k -> ConcurrentHashMap.newKeySet())
                            .add((MultiClientChatServer.IClient) this);

                    send("::ROOM_OK::" + room.id() + "::" + room.name());

                    // Send history
                    send("::HBEGIN::");
                    for (String h : MultiClientChatServer.getHistory(roomId)) send(h);
                    send("::HEND::");

                    MultiClientChatServer.broadcastUsers(roomId);
                    inRoom = true;

                } else if (line.equals("::ROOMS::")) {
                    sendRoomList(); // refresh

                } else if (line.startsWith("::ADDROOM::") &&
                           "ADMIN".equals(MultiClientChatServer.getRole(username))) {
                    // Admin can create a room from client: ::ADDROOM::roomname
                    String name = line.substring("::ADDROOM::".length()).trim();
                    if (name.isBlank()) { send("::ROOM_ERR::Kein Raumname"); continue; }
                    MultiClientChatServer.Room r = MultiClientChatServer.createRoom(name, username);
                    if (r == null) { send("::ROOM_ERR::Name bereits vergeben"); continue; }
                    System.out.println("[Room] Admin " + username + " erstellte Raum: " + name);
                    sendRoomList(); // push updated list

                } else {
                    send("::ROOM_ERR::Bitte zuerst einem Raum beitreten");
                }
            }

            // ── CHAT PHASE ────────────────────────────────────────────────
            String line;
            while ((line = in.readLine()) != null) {
                String trimmed = line.strip();
                if (trimmed.isEmpty()) continue;
                if ("bye".equalsIgnoreCase(trimmed)) break;

                // Leave Handler
                if (trimmed.equals("::LEAVE::")) {
                    MultiClientChatServer.removeClient(this, currentRoomId);
                    currentRoomId = -1;
                    inRoom = false;
                    sendRoomList();
                    break;
                }

                // Image protocol
                if (MultiClientChatServer.handleImageProtocol(
                        username, currentRoomId, trimmed, this)) continue;

                // Normal text
                String msg = username + ": " + trimmed;
                MultiClientChatServer.saveMessage(currentRoomId, username, "TEXT", trimmed, null);
                MultiClientChatServer.broadcastRoom(currentRoomId, msg, this);
                System.out.println("[" + MultiClientChatServer.getRoomById(currentRoomId).name()
                        + "] " + msg);
            }

        } catch (IOException e) {
            System.err.println("Verbindungsfehler (" + username + "): " + e.getMessage());
        } finally {
            try { socket.close(); } catch (IOException ignored) {}
            if (currentRoomId >= 0) MultiClientChatServer.removeClient(this, currentRoomId);
            System.out.println("[Disconnect] " + (username != null ? username : "unbekannt"));
        }
    }

    private void sendRoomList() {
        List<MultiClientChatServer.Room> rooms = MultiClientChatServer.getAllRooms();
        StringBuilder sb = new StringBuilder("::ROOMLIST::");
        for (int i = 0; i < rooms.size(); i++) {
            MultiClientChatServer.Room r = rooms.get(i);
            sb.append(r.id()).append(":").append(r.name());
            if (i < rooms.size() - 1) sb.append(",");
        }
        send(sb.toString());
    }
}

// ═════════════════════════════════════════════════════════════════════════
// WEBSOCKET SERVER
// ═════════════════════════════════════════════════════════════════════════
class WsChatServer extends WebSocketServer {

    WsChatServer(int port) {
        super(new java.net.InetSocketAddress(port));
        setReuseAddr(true);
    }

    @Override
    public void onOpen(WebSocket ws, ClientHandshake hs) {
        WsClientState s = new WsClientState();
        s.ws = ws;
        ws.setAttachment(s);
        ws.send("::HELLO::");
        System.out.println("[WS] Verbunden: " + ws.getRemoteSocketAddress());
    }

    @Override
    public void onMessage(WebSocket ws, String message) {
        WsClientState state = ws.getAttachment();
        if (state == null) return;
        String line = message.strip();
        if (line.isEmpty()) return;

        // ── AUTH ──────────────────────────────────────────────────────────
        if (!state.authed) {
            if (line.startsWith("::REGISTER::")) {
                String[] p = line.substring("::REGISTER::".length()).split("::", 2);
                if (p.length < 2 || p[0].isBlank() || p[1].isBlank()) {
                    ws.send("::AUTH_ERR::Ungültige Eingabe"); return;
                }
                String u = p[0].trim(), pw = p[1];
                if (MultiClientChatServer.userExists(u)) {
                    ws.send("::AUTH_ERR::Benutzername bereits vergeben");
                } else {
                    MultiClientChatServer.registerUser(u, pw);
                    state.username = u; state.authed = true;
                    ws.send("::AUTH_OK::" + u + "::" + MultiClientChatServer.getRole(u));
                    sendRoomList(ws);
                }
            } else if (line.startsWith("::LOGIN::")) {
                String[] p = line.substring("::LOGIN::".length()).split("::", 2);
                if (p.length < 2) { ws.send("::AUTH_ERR::Ungültige Eingabe"); return; }
                String u = p[0].trim(), pw = p[1];
                if (MultiClientChatServer.checkLogin(u, pw)) {
                    state.username = u; state.authed = true;
                    ws.send("::AUTH_OK::" + u + "::" + MultiClientChatServer.getRole(u));
                    sendRoomList(ws);
                } else {
                    ws.send("::AUTH_ERR::Falscher Benutzername oder Passwort");
                }
            }
            return;
        }

        // ── ROOM SELECTION ────────────────────────────────────────────────
        if (state.roomId < 0) {
            if (line.startsWith("::JOIN::")) {
                int roomId;
                try { roomId = Integer.parseInt(line.substring("::JOIN::".length()).trim()); }
                catch (NumberFormatException e) { ws.send("::ROOM_ERR::Ungültige Raum-ID"); return; }
                MultiClientChatServer.Room room = MultiClientChatServer.getRoomById(roomId);
                if (room == null) { ws.send("::ROOM_ERR::Raum nicht gefunden"); return; }
                state.roomId = roomId;
                MultiClientChatServer.roomClients
                        .computeIfAbsent(roomId, k -> ConcurrentHashMap.newKeySet())
                        .add(state);
                ws.send("::ROOM_OK::" + room.id() + "::" + room.name());
                ws.send("::HBEGIN::");
                for (String h : MultiClientChatServer.getHistory(roomId)) ws.send(h);
                ws.send("::HEND::");
                MultiClientChatServer.broadcastUsers(roomId);
            } else if (line.equals("::ROOMS::")) {
                sendRoomList(ws);
            } else if (line.startsWith("::ADDROOM::") &&
                       "ADMIN".equals(MultiClientChatServer.getRole(state.username))) {
                String name = line.substring("::ADDROOM::".length()).trim();
                if (!name.isBlank()) {
                    MultiClientChatServer.Room r = MultiClientChatServer.createRoom(name, state.username);
                    if (r == null) ws.send("::ROOM_ERR::Name bereits vergeben");
                    else sendRoomList(ws);
                }
            }
            return;
        }

        // ── CHAT ──────────────────────────────────────────────────────────
        if (line.equals("::LEAVE::")) {
            MultiClientChatServer.removeClient(state, state.roomId);
            state.roomId = -1;
            sendRoomList(ws);
            return;
        }
        if (MultiClientChatServer.handleImageProtocol(state.username, state.roomId, line, state)) return;

        String msg = state.username + ": " + line;
        MultiClientChatServer.saveMessage(state.roomId, state.username, "TEXT", line, null);
        MultiClientChatServer.broadcastRoom(state.roomId, msg, state);
    }

    @Override
    public void onClose(WebSocket ws, int code, String reason, boolean remote) {
        WsClientState state = ws.getAttachment();
        if (state != null && state.roomId >= 0)
            MultiClientChatServer.removeClient(state, state.roomId);
        System.out.println("[WS] Getrennt: " + ws.getRemoteSocketAddress());
    }

    @Override public void onError(WebSocket ws, Exception e) {
        System.err.println("[WS] Fehler: " + e.getMessage());
    }
    @Override public void onStart() {
        System.out.println("[WS] WebSocket-Server gestartet auf Port " + getPort());
    }

    private void sendRoomList(WebSocket ws) {
        List<MultiClientChatServer.Room> rooms = MultiClientChatServer.getAllRooms();
        StringBuilder sb = new StringBuilder("::ROOMLIST::");
        for (int i = 0; i < rooms.size(); i++) {
            MultiClientChatServer.Room r = rooms.get(i);
            sb.append(r.id()).append(":").append(r.name());
            if (i < rooms.size() - 1) sb.append(",");
        }
        ws.send(sb.toString());
    }
}

// ─────────────────────────────────────────────────────────────────────────
// WS CLIENT STATE  (attached to each WebSocket connection)
// ─────────────────────────────────────────────────────────────────────────
class WsClientState implements MultiClientChatServer.IClient {
    String  username = null;
    boolean authed   = false;
    int     roomId   = -1;
    WebSocket ws;

    // IClient interface
    @Override public String getUsername() { return username; }
    @Override public void send(String msg) {
        if (ws != null && ws.isOpen()) ws.send(msg);
    }
}
