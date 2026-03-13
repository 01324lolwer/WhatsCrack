import javafx.application.Application;
import javafx.application.Platform;
import javafx.geometry.*;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.image.*;
import javafx.scene.input.*;
import javafx.scene.layout.*;
import javafx.scene.text.*;
import javafx.stage.*;
import javafx.collections.*;

import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;

public class ChatClientFX extends Application {

    // ── SCREENS ───────────────────────────────────────────────────────────
    private Stage    stage;
    private Scene    loginScene;
    private Scene    roomScene;
    private Scene    chatScene;

    // ── LOGIN SCREEN ──────────────────────────────────────────────────────
    private TextField     tfLoginHost, tfLoginPort, tfLoginUser, tfLoginPass;
    private ToggleGroup   tgMode;        // LOGIN / REGISTER
    private Label         lblLoginError;
    private Button        btnLoginSubmit;

    // ── ROOM SCREEN ───────────────────────────────────────────────────────
    private ListView<RoomItem> lvRooms;
    private ObservableList<RoomItem> roomItems = FXCollections.observableArrayList();
    private Label    lblRoomUser;
    private TextField tfNewRoom;
    private Button   btnCreateRoom;
    private VBox     adminBox;           // only visible for admins

    // ── CHAT SCREEN ───────────────────────────────────────────────────────
    private ScrollPane chatScroll;
    private VBox       chatBox;
    private TextField  tfMessage;
    private Button     btnSend, btnSendImage, btnLeaveRoom;
    private Label      lblRoomName;
    private ListView<String> lvUsers;
    private ObservableList<String> users = FXCollections.observableArrayList();

    // ── STATE ─────────────────────────────────────────────────────────────
    private ChatConnection connection;
    private String  currentName;
    private String  currentRole;
    private boolean loadingHistory = false;
    private int     currentRoomId  = -1;
    private String  currentRoomName = "";

    // Rooms received from server: id -> name
    private final Map<Integer, String> knownRooms = new LinkedHashMap<>();

    private static final int B64_CHUNK = 200_000;

    // ── REPLY STATE ───────────────────────────────────────────────────────
    private String replyToSender  = null;
    private String replyToBody    = null;  // null if replying to image
    private String replyToIsImage = null;  // filename if replying to image
    private HBox   replyBar       = null;
    private VBox   bottomBox      = null;

    // ── ROOM ITEM ─────────────────────────────────────────────────────────
    record RoomItem(int id, String name) {
        @Override public String toString() { return name; }
    }

    // ═════════════════════════════════════════════════════════════════════
    // START
    // ═════════════════════════════════════════════════════════════════════
    @Override
    public void start(Stage stage) {
        this.stage = stage;
        stage.setTitle("WhatsCrack");

        loginScene = buildLoginScene();
        roomScene  = buildRoomScene();
        chatScene  = buildChatScene();

        stage.setScene(loginScene);
        stage.show();
        stage.setOnCloseRequest(e -> { disconnect(); Platform.exit(); });
    }

    // ═════════════════════════════════════════════════════════════════════
    // LOGIN SCENE
    // ═════════════════════════════════════════════════════════════════════
    private Scene buildLoginScene() {
        // Mode toggle
        RadioButton rbLogin    = new RadioButton("Anmelden");
        RadioButton rbRegister = new RadioButton("Registrieren");
        tgMode = new ToggleGroup();
        rbLogin.setToggleGroup(tgMode);
        rbRegister.setToggleGroup(tgMode);
        rbLogin.setSelected(true);
        HBox modeBox = new HBox(16, rbLogin, rbRegister);
        modeBox.setAlignment(Pos.CENTER);

        // Fields
        tfLoginHost = new TextField("127.0.0.1"); tfLoginHost.setPrefWidth(170);
        tfLoginPort = new TextField("60000");      tfLoginPort.setPrefWidth(80);
        tfLoginUser = new TextField();             tfLoginUser.setPromptText("Benutzername");
        tfLoginPass = new PasswordField();         tfLoginPass.setPromptText("Passwort");

        lblLoginError = new Label();
        lblLoginError.setStyle("-fx-text-fill: #cc3333; -fx-font-size: 12px;");
        lblLoginError.setWrapText(true);
        lblLoginError.setVisible(false);

        btnLoginSubmit = new Button("Anmelden");
        btnLoginSubmit.setMaxWidth(Double.MAX_VALUE);
        btnLoginSubmit.setDefaultButton(true);
        btnLoginSubmit.setStyle(
                "-fx-background-color: #075e54; -fx-text-fill: white; -fx-font-weight: bold;");

        // Layout
        GridPane grid = new GridPane();
        grid.setHgap(10); grid.setVgap(10);
        grid.addRow(0, new Label("Server:"), new HBox(6, tfLoginHost, new Label(":"), tfLoginPort));
        grid.addRow(1, new Label("Name:"),   tfLoginUser);
        grid.addRow(2, new Label("Passwort:"), tfLoginPass);

        VBox card = new VBox(14,
                new Label("WhatsCrack") {{ setStyle("-fx-font-size:22px;-fx-font-weight:bold;-fx-text-fill:#075e54;"); }},
                modeBox,
                grid,
                lblLoginError,
                btnLoginSubmit
        );
        card.setAlignment(Pos.CENTER);
        card.setPadding(new Insets(30));
        card.setMaxWidth(380);
        card.setStyle("-fx-background-color:#ffffff;-fx-background-radius:14;-fx-border-color:#ddd;-fx-border-radius:14;-fx-border-width:1;");

        StackPane root = new StackPane(card);
        root.setStyle("-fx-background-color:#ece5dd;");

        rbLogin.selectedProperty().addListener((o, ov, nv) ->
                btnLoginSubmit.setText(nv ? "Anmelden" : "Registrieren"));
        rbRegister.selectedProperty().addListener((o, ov, nv) ->
                btnLoginSubmit.setText(nv ? "Registrieren" : "Anmelden"));

        btnLoginSubmit.setOnAction(e -> submitAuth());
        tfLoginPass.setOnAction(e -> submitAuth());

        return new Scene(root, 480, 380);
    }

    // ═════════════════════════════════════════════════════════════════════
    // ROOM SCENE
    // ═════════════════════════════════════════════════════════════════════
    private Scene buildRoomScene() {
        lblRoomUser = new Label();
        lblRoomUser.setStyle("-fx-font-size:13px;-fx-text-fill:#cceeea;");

        Button btnLogout = new Button("Abmelden");
        btnLogout.setOnAction(e -> logout());

        HBox topBar = new HBox(10, lblRoomUser, new Region() {{ HBox.setHgrow(this, Priority.ALWAYS); }}, btnLogout);
        topBar.setPadding(new Insets(10, 14, 10, 14));
        topBar.setAlignment(Pos.CENTER_LEFT);
        topBar.setStyle("-fx-background-color:#075e54;-fx-border-color:#064a42;-fx-border-width:0 0 1 0;");

        lvRooms = new ListView<>(roomItems);
        lvRooms.setPlaceholder(new Label("Keine Räume vorhanden"));
        

        Button btnJoin = new Button("Beitreten →");
        btnJoin.setMaxWidth(Double.MAX_VALUE);
        btnJoin.setStyle("-fx-background-color:#25d366;-fx-text-fill:black;-fx-font-weight:bold;");
        btnJoin.setOnAction(e -> joinSelectedRoom());
        lvRooms.setOnMouseClicked(e -> { if (e.getClickCount() == 2) joinSelectedRoom(); });

        Button btnRefresh = new Button("⟳ Aktualisieren");
        btnRefresh.setOnAction(e -> { if (connection != null) connection.send("::ROOMS::"); });

        // Admin: create room
        tfNewRoom = new TextField(); tfNewRoom.setPromptText("Neuer Raumname …");
        btnCreateRoom = new Button("+ Erstellen");
        btnCreateRoom.setOnAction(e -> createRoom());
        tfNewRoom.setOnAction(e -> createRoom());
        adminBox = new VBox(8,
                new Label("Admin — Neuen Raum erstellen:") {{ setStyle("-fx-font-size:11px;-fx-text-fill:#555;"); }},
                new HBox(6, tfNewRoom, btnCreateRoom) {{ HBox.setHgrow(tfNewRoom, Priority.ALWAYS); }}
        );
        adminBox.setPadding(new Insets(10, 0, 0, 0));
        adminBox.setVisible(false);
        adminBox.setManaged(false);

        VBox body = new VBox(10,
                new Label("Chatrooms wählen:") {{ setStyle("-fx-font-size:15px;-fx-font-weight:bold;-fx-text-fill:#111;"); }},
                lvRooms,
                new HBox(6, btnRefresh, new Region() {{ HBox.setHgrow(this, Priority.ALWAYS); }}, btnJoin),
                adminBox
        );
        VBox.setVgrow(lvRooms, Priority.ALWAYS);
        body.setPadding(new Insets(16));
        body.setStyle("-fx-background-color:#ece5dd;");

        BorderPane root = new BorderPane();
        root.setTop(topBar);
        root.setCenter(body);
        root.setStyle("-fx-background-color:#ece5dd;");

        return new Scene(root, 480, 420);
    }

    // ═════════════════════════════════════════════════════════════════════
    // CHAT SCENE
    // ═════════════════════════════════════════════════════════════════════
    private Scene buildChatScene() {
        // Top bar
        lblRoomName = new Label();
        lblRoomName.setStyle("-fx-font-size:14px;-fx-font-weight:bold;-fx-text-fill:#ffffff;");
        btnLeaveRoom = new Button("← Räume");
        btnLeaveRoom.setOnAction(e -> leaveRoom());

        HBox topBar = new HBox(10,
                new Label("WhatsCrack") {{ setStyle("-fx-font-size:13px;-fx-font-weight:bold;-fx-text-fill:#ffffff;"); }},
                new Label("/") {{ setStyle("-fx-text-fill:#aed3ce;"); }},
                lblRoomName,
                new Region() {{ HBox.setHgrow(this, Priority.ALWAYS); }},
                btnLeaveRoom
        );
        topBar.setAlignment(Pos.CENTER_LEFT);
        topBar.setPadding(new Insets(10, 14, 10, 14));
        topBar.setStyle("-fx-background-color:#075e54;-fx-border-color:#064a42;-fx-border-width:0 0 1 0;");

        // Chat area
        chatBox = new VBox(6);
        chatBox.setPadding(new Insets(10));
        chatBox.getStyleClass().add("chat-root");
        chatScroll = new ScrollPane(chatBox);
        chatScroll.setFitToWidth(true);
        chatScroll.setStyle("-fx-background-color: #ece5dd; -fx-background: #ece5dd;");

        // Users list
        lvUsers = new ListView<>(users);
        lvUsers.setPrefWidth(180);
        lvUsers.setPlaceholder(new Label("Keine Nutzer"));
        VBox sideBar = new VBox(6,
                new Label("Aktive Nutzer") {{ setStyle("-fx-font-size:11px;-fx-font-weight:bold;"); }},
                lvUsers
        );
        VBox.setVgrow(lvUsers, Priority.ALWAYS);
        sideBar.setPadding(new Insets(10));
        sideBar.setStyle("-fx-background-color:#f0f0f0;-fx-border-color:#ddd;-fx-border-width:0 0 0 1;");

        // Input bar
        tfMessage = new TextField();
        tfMessage.setPromptText("Nachricht eingeben …");
        tfMessage.setDisable(true);
        tfMessage.setOnAction(e -> sendText());

        btnSend = new Button("Senden");
        btnSend.setDisable(true);
        btnSend.setDefaultButton(true);
        btnSend.setStyle("-fx-background-color:#075e54;-fx-text-fill:white;-fx-font-weight:bold;");
        btnSend.setOnAction(e -> sendText());

        btnSendImage = new Button("📎");
        btnSendImage.setDisable(true);
        btnSendImage.setOnAction(e -> pickAndSendImage());

        HBox inputBar = new HBox(8, tfMessage, btnSendImage, btnSend);
        HBox.setHgrow(tfMessage, Priority.ALWAYS);
        inputBar.setPadding(new Insets(10));
        inputBar.setAlignment(Pos.CENTER);
        inputBar.setStyle("-fx-background-color:#f0f0f0;-fx-border-color:#ddd;-fx-border-width:1 0 0 0;");

        replyBar = new HBox();
        replyBar.setVisible(false);
        replyBar.setManaged(false);

        bottomBox = new VBox(replyBar, inputBar);
        bottomBox.setStyle("-fx-background-color:#f0f0f0;");

        SplitPane split = new SplitPane(chatScroll, sideBar);
        split.setDividerPositions(0.78);

        BorderPane root = new BorderPane();
        root.setTop(topBar);
        root.setCenter(split);
        root.setBottom(bottomBox);

        Scene scene = new Scene(root, 1080, 680);
        try {
            String css = Objects.requireNonNull(
                getClass().getResource("chat.css")).toExternalForm();
            scene.getStylesheets().add(css);
        } catch (Exception e) {
            System.err.println("chat.css nicht gefunden: " + e.getMessage());
        }
        return scene;
    }

    // ═════════════════════════════════════════════════════════════════════
    // AUTH
    // ═════════════════════════════════════════════════════════════════════
    private void submitAuth() {
        String host = tfLoginHost.getText().trim();
        String portStr = tfLoginPort.getText().trim();
        String user = tfLoginUser.getText().trim();
        String pass = tfLoginPass.getText();

        if (host.isEmpty() || portStr.isEmpty() || user.isEmpty() || pass.isEmpty()) {
            showLoginError("Bitte alle Felder ausfüllen.");
            return;
        }

        int port;
        try { port = Integer.parseInt(portStr); }
        catch (NumberFormatException e) { showLoginError("Port ist keine Zahl."); return; }

        boolean isRegister = ((RadioButton) tgMode.getSelectedToggle()).getText().startsWith("Reg");
        String authCmd = isRegister
                ? "::REGISTER::" + user + "::" + pass
                : "::LOGIN::" + user + "::" + pass;

        btnLoginSubmit.setDisable(true);
        hideLoginError();

        connection = new ChatConnection(host, port, null,
                null,
                line -> Platform.runLater(() -> handleAuthLine(line, authCmd, user)),
                reason -> Platform.runLater(() -> {
                    showLoginError("Verbindung getrennt.");
                    btnLoginSubmit.setDisable(false);
                }),
                err -> Platform.runLater(() -> {
                    showLoginError("Verbindungsfehler: " + err);
                    btnLoginSubmit.setDisable(false);
                })
        );
        connection.open();
    }

    private void handleAuthLine(String line, String authCmd, String user) {
        if (line == null) return;

        if (line.equals("::HELLO::")) {
            // Server is ready — send auth command
            connection.send(authCmd);
            return;
        }

        if (line.startsWith("::AUTH_OK::")) {
            // ::AUTH_OK::username::role
            String[] p = line.substring("::AUTH_OK::".length()).split("::", 2);
            currentName = p[0];
            currentRole = p.length > 1 ? p[1] : "USER";

            // Switch connection to room/chat handler
            connection.setOnLine(msg -> Platform.runLater(() -> handleRoomOrChatLine(msg)));

            lblRoomUser.setText("Eingeloggt als: " + currentName +
                    ("ADMIN".equals(currentRole) ? " [Admin]" : ""));

            if ("ADMIN".equals(currentRole)) {
                adminBox.setVisible(true);
                adminBox.setManaged(true);
            }

            stage.setScene(roomScene);
            stage.setTitle("WhatsCrack — Räume");
            return;
        }

        if (line.startsWith("::AUTH_ERR::")) {
            showLoginError(line.substring("::AUTH_ERR::".length()));
            btnLoginSubmit.setDisable(false);
            return;
        }
    }

    private void showLoginError(String msg) {
        lblLoginError.setText(msg);
        lblLoginError.setVisible(true);
    }

    private void hideLoginError() {
        lblLoginError.setVisible(false);
    }

    // ═════════════════════════════════════════════════════════════════════
    // ROOM SELECTION
    // ═════════════════════════════════════════════════════════════════════
    private void handleRoomOrChatLine(String line) {
        if (line == null) return;

        if (line.startsWith("::ROOMLIST::")) {
            parseRoomList(line.substring("::ROOMLIST::".length()));
            return;
        }

        if (line.startsWith("::ROOM_OK::")) {
            // ::ROOM_OK::id::name
            String[] p = line.substring("::ROOM_OK::".length()).split("::", 2);
            currentRoomId   = Integer.parseInt(p[0]);
            currentRoomName = p.length > 1 ? p[1] : "Raum";
            lblRoomName.setText(currentRoomName);
            stage.setTitle("WhatsCrack — " + currentRoomName);
            tfMessage.setDisable(false);
            btnSend.setDisable(false);
            btnSendImage.setDisable(false);
            chatBox.getChildren().clear();
            stage.setScene(chatScene);
            return;
        }

        if (line.startsWith("::ROOM_ERR::")) {
            alert(line.substring("::ROOM_ERR::".length()));
            return;
        }

        // Chat messages (only if we're in a room)
        handleChatLine(line);
    }

    private void parseRoomList(String payload) {
        roomItems.clear();
        knownRooms.clear();
        if (payload.isBlank()) return;
        for (String entry : payload.split(",")) {
            String[] p = entry.split(":", 2);
            if (p.length == 2) {
                try {
                    int id = Integer.parseInt(p[0]);
                    String name = p[1];
                    roomItems.add(new RoomItem(id, name));
                    knownRooms.put(id, name);
                } catch (NumberFormatException ignored) {}
            }
        }
    }

    private void joinSelectedRoom() {
        RoomItem selected = lvRooms.getSelectionModel().getSelectedItem();
        if (selected == null) { alert("Bitte einen Raum auswählen."); return; }
        connection.send("::JOIN::" + selected.id());
    }

    private void createRoom() {
        String name = tfNewRoom.getText().trim();
        if (name.isBlank()) return;
        connection.send("::ADDROOM::" + name);
        tfNewRoom.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // CHAT
    // ═════════════════════════════════════════════════════════════════════
    private void handleChatLine(String line) {
        if (line == null) return;
        String trimmed = line.strip();

        // ── Erlaubte Protokoll-Nachrichten ────────────────────────────────
        if (trimmed.startsWith("::USERS::")) {
            String list = trimmed.substring("::USERS::".length());
            String[] arr = Arrays.stream(list.split(","))
                    .map(String::trim).filter(s -> !s.isEmpty())
                    .toArray(String[]::new);
            users.setAll(arr);
            return;
        }

        if (trimmed.equals("::HBEGIN::")) { loadingHistory = true;  return; }
        if (trimmed.equals("::HEND::"))   { loadingHistory = false; return; }

        if (trimmed.startsWith("::IMAGE::")) {
            String[] p = trimmed.substring("::IMAGE::".length()).split("::", 3);
            if (p.length == 3) {
                String sender = p[0].trim();
                boolean out   = sender.equals(currentName);
                if (!loadingHistory && out) return;
                try {
                    byte[] data = Base64.getDecoder().decode(p[2]);
                    // Check for reply tag in filename: filename||REPLY||sender||§||body
                    String filenameField = p[1].trim();
                    if (filenameField.contains("||REPLY||")) {
                        String[] fp = filenameField.split("\\|\\|REPLY\\|\\|", 2);
                        String actualFilename = fp[0];
                        String[] rp = fp[1].split("\\|\\|§\\|\\|", 2);
                        String rSender = rp[0];
                        String rBody   = rp.length > 1 ? rp[1] : "";
                        addWhatsImageWithReply(sender, actualFilename, data, out, rSender, rBody);
                    } else {
                        addWhatsImage(sender, filenameField, data, out);
                    }
                } catch (IllegalArgumentException e) {
                    addSystemLine("Bild konnte nicht geladen werden.");
                }
            }
            return;
        }

        // Reply: ::REPLY::sender::§::quotedBody::§::newBody  (broadcast from server as "sender: ::REPLY::...")
        // Actually server broadcasts as "sender: ::REPLY::quoteSender::§::quoteBody::§::body"
        // We handle it below in the text parse

        // ── Alles andere mit :: ignorieren ────────────────────────────────
        if (trimmed.startsWith("::")) return;

        // ── Text-Nachrichten: nur "Name: Text" Format anzeigen ────────────
        int sep = trimmed.indexOf(": ");
        if (sep > 0) {
            String sender = trimmed.substring(0, sep);
            String body   = trimmed.substring(sep + 2);
            boolean out   = sender.equals(currentName);
            if (!loadingHistory && out) return;

            // Check if body is a reply: ::REPLY::quoteSender::§::quoteBody::§::actualBody
            if (body.startsWith("::REPLY::")) {
                String[] rp = body.substring("::REPLY::".length()).split("::§::", 3);
                if (rp.length == 3) {
                    addWhatsTextWithReply(sender, rp[2], rp[0], rp[1], out);
                    return;
                }
            }
            addWhatsText(sender, body, out);
        }
        // Alles ohne "Name: " Format (Systemzeilen etc.) wird ignoriert
    }

    private void leaveRoom() {
        currentRoomId = -1;
        chatBox.getChildren().clear();
        users.clear();
        tfMessage.setDisable(true);
        btnSend.setDisable(true);
        btnSendImage.setDisable(true);
        connection.send("::LEAVE::");
        connection.setOnLine(l -> Platform.runLater(() -> handleRoomOrChatLine(l)));
        stage.setScene(roomScene);
        stage.setTitle("WhatsCrack — Räume");
    }

    private void logout() {
        disconnect();
        btnLoginSubmit.setDisable(false);
        tfLoginPass.clear();
        hideLoginError();
        roomItems.clear();
        users.clear();
        adminBox.setVisible(false);
        adminBox.setManaged(false);
        stage.setScene(loginScene);
        stage.setTitle("WhatsCrack");
    }

    // ═════════════════════════════════════════════════════════════════════
    // SEND
    // ═════════════════════════════════════════════════════════════════════
    private void sendText() {
        String text = tfMessage.getText().trim();
        if (text.isEmpty() || connection == null || currentRoomId < 0) return;
        if (replyToSender != null) {
            String quoteBody = replyToIsImage != null ? "📷 " + replyToIsImage : replyToBody;
            String msg = "::REPLY::" + replyToSender + "::§::" + quoteBody + "::§::" + text;
            connection.send(msg);
            addWhatsTextWithReply(currentName, text, replyToSender, quoteBody, true);
            clearReply();
        } else {
            connection.send(text);
            addWhatsText(currentName, text, true);
        }
        tfMessage.clear();
    }

    private void setReply(String sender, String body) {
        setReplyInternal(sender, body, null);
    }

    private void setReplyImage(String sender, String filename) {
        setReplyInternal(sender, null, filename);
    }

    private void setReplyInternal(String sender, String body, String imageFilename) {
        replyToSender  = sender;
        replyToBody    = body;
        replyToIsImage = imageFilename;

        replyBar.getChildren().clear();
        String preview = imageFilename != null
                ? "📷 " + imageFilename
                : (body != null && body.length() > 60 ? body.substring(0, 60) + "…" : body);
        Label lbl = new Label("↩ " + sender + ": " + preview);
        lbl.setStyle("-fx-font-size:11px;-fx-text-fill:#075e54;-fx-padding:4 8 4 8;");
        Button btnCancel = new Button("✕");
        btnCancel.setStyle("-fx-background-color:transparent;-fx-text-fill:#888;-fx-cursor:hand;");
        btnCancel.setOnAction(e -> clearReply());
        Region spacer = new Region(); HBox.setHgrow(spacer, Priority.ALWAYS);
        replyBar.getChildren().addAll(lbl, spacer, btnCancel);
        replyBar.setStyle("-fx-background-color:#e8f5e9;-fx-border-color:#c8e6c9;-fx-border-width:0 0 1 0;-fx-padding:2 4 2 4;");
        replyBar.setVisible(true);
        replyBar.setManaged(true);
        tfMessage.requestFocus();
    }

    private void clearReply() {
        replyToSender  = null;
        replyToBody    = null;
        replyToIsImage = null;
        replyBar.setVisible(false);
        replyBar.setManaged(false);
    }

    private void pickAndSendImage() {
        if (connection == null || currentRoomId < 0) return;
        FileChooser chooser = new FileChooser();
        chooser.setTitle("Bild auswählen");
        chooser.getExtensionFilters().add(
                new FileChooser.ExtensionFilter("Bilder", "*.png","*.jpg","*.jpeg","*.gif","*.bmp","*.webp"));
        File file = chooser.showOpenDialog(stage);
        if (file == null) return;

        try {
            byte[] bytes = Files.readAllBytes(file.toPath());
            String b64 = Base64.getEncoder().encodeToString(bytes);
            String id  = UUID.randomUUID().toString();

            // Include reply info in filename field: filename||REPLY||sender||§||body
            String replyTag = "";
            String rSender = replyToSender, rBody = replyToIsImage != null
                    ? "📷 " + replyToIsImage : replyToBody;
            if (rSender != null) replyTag = "||REPLY||" + rSender + "||§||" + rBody;

            connection.send("::IBEGIN::" + file.getName() + replyTag + "::" + b64.length() + "::" + id);
            int seq = 0;
            for (int i = 0; i < b64.length(); i += B64_CHUNK) {
                connection.send("::ICHUNK::" + id + "::" + seq + "::" +
                        b64.substring(i, Math.min(i + B64_CHUNK, b64.length())));
                seq++;
            }
            connection.send("::IEND::" + id);

            if (rSender != null) {
                addWhatsImageWithReply(currentName, file.getName(), bytes, true, rSender, rBody);
                clearReply();
            } else {
                addWhatsImage(currentName, file.getName(), bytes, true);
            }
        } catch (IOException e) {
            alert("Bild konnte nicht gelesen werden: " + e.getMessage());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // UI HELPERS
    // ═════════════════════════════════════════════════════════════════════
    private double maxBubbleWidth() {
        double w = chatScroll.getWidth() > 0 ? chatScroll.getWidth() : 900;
        return Math.max(220, Math.min(520, w * 0.7));
    }

    private HBox makeLine(boolean outgoing) {
        HBox line = new HBox(8);
        line.setPadding(new Insets(4, 12, 4, 12));
        line.setAlignment(Pos.TOP_LEFT);
        if (outgoing) {
            Region spacer = new Region();
            HBox.setHgrow(spacer, Priority.ALWAYS);
            line.getChildren().add(spacer);
        }
        return line;
    }

    private VBox makeBubble(boolean outgoing) {
        VBox bubble = new VBox(2);
        bubble.getStyleClass().addAll("bubble", outgoing ? "bubble-out" : "bubble-in");
        bubble.setMaxWidth(maxBubbleWidth());
        chatScroll.widthProperty().addListener((o, ov, nv) -> bubble.setMaxWidth(maxBubbleWidth()));
        return bubble;
    }

    private void addSystemLine(String text) {
        TextFlow flow = new TextFlow(new Text(text));
        flow.getStyleClass().add("msg-text");
        HBox line = new HBox(flow);
        line.setPadding(new Insets(4, 12, 4, 12));
        line.setAlignment(Pos.CENTER);
        chatBox.getChildren().add(line);
        Platform.runLater(() -> chatScroll.setVvalue(1.0));
    }

    private void addWhatsText(String sender, String body, boolean outgoing) {
        addWhatsTextWithReply(sender, body, null, null, outgoing);
    }

    private void addWhatsTextWithReply(String sender, String body,
                                        String replySender, String replyBody,
                                        boolean outgoing) {
        HBox line   = makeLine(outgoing);
        VBox bubble = makeBubble(outgoing);

        if (!outgoing) {
            Label name = new Label(sender);
            name.getStyleClass().add("msg-sender");
            bubble.getChildren().add(name);
        }

        // Quote block
        if (replySender != null) {
            String preview = replyBody != null && replyBody.length() > 60
                    ? replyBody.substring(0, 60) + "…" : replyBody;
            VBox quote = new VBox(2);
            quote.setStyle("-fx-background-color:rgba(0,0,0,0.06);-fx-background-radius:6;" +
                           "-fx-padding:4 8 4 8;-fx-border-color:#075e54;" +
                           "-fx-border-width:0 0 0 3;");
            Label qName = new Label(replySender);
            qName.setStyle("-fx-font-weight:bold;-fx-font-size:11px;-fx-text-fill:#075e54;");
            Label qText = new Label(preview);
            qText.setStyle("-fx-font-size:11px;-fx-text-fill:#555;");
            qText.setWrapText(true);
            quote.getChildren().addAll(qName, qText);
            bubble.getChildren().add(quote);
        }

        TextFlow flow = new TextFlow(new Text(body));
        flow.getStyleClass().add("msg-text");
        flow.setMaxWidth(maxBubbleWidth());

        Label meta = new Label(LocalTime.now().truncatedTo(ChronoUnit.MINUTES).toString());
        meta.getStyleClass().add("msg-meta");

        bubble.getChildren().addAll(flow, meta);

        // Context menu: Antworten + Kopieren
        ContextMenu cm = new ContextMenu();
        MenuItem miReply = new MenuItem("↩ Antworten");
        miReply.setOnAction(e -> setReply(sender, body));
        MenuItem miCopy = new MenuItem("Kopieren");
        miCopy.setOnAction(e -> {
            ClipboardContent cc = new ClipboardContent();
            cc.putString(body);
            Clipboard.getSystemClipboard().setContent(cc);
        });
        cm.getItems().addAll(miReply, miCopy);
        bubble.setOnContextMenuRequested(ev -> cm.show(bubble, ev.getScreenX(), ev.getScreenY()));

        line.getChildren().add(bubble);
        if (!outgoing) line.getChildren().add(new Region());
        chatBox.getChildren().add(line);
        Platform.runLater(() -> chatScroll.setVvalue(1.0));
    }

    private void addWhatsImage(String sender, String filename, byte[] data, boolean outgoing) {
        addWhatsImageWithReply(sender, filename, data, outgoing, null, null);
    }

    private void addWhatsImageWithReply(String sender, String filename, byte[] data,
                                         boolean outgoing, String replySender, String replyBody) {
        HBox line   = makeLine(outgoing);
        VBox bubble = makeBubble(outgoing);

        if (!outgoing) {
            Label name = new Label(sender);
            name.getStyleClass().add("msg-sender");
            bubble.getChildren().add(name);
        }

        // Quote block for image replies
        if (replySender != null) {
            String preview = replyBody != null && replyBody.length() > 60
                    ? replyBody.substring(0, 60) + "…" : replyBody;
            VBox quote = new VBox(2);
            quote.setStyle("-fx-background-color:rgba(0,0,0,0.06);-fx-background-radius:6;" +
                           "-fx-padding:4 8 4 8;-fx-border-color:#075e54;-fx-border-width:0 0 0 3;");
            Label qName = new Label(replySender);
            qName.setStyle("-fx-font-weight:bold;-fx-font-size:11px;-fx-text-fill:#075e54;");
            Label qText = new Label(preview);
            qText.setStyle("-fx-font-size:11px;-fx-text-fill:#555;");
            qText.setWrapText(true);
            quote.getChildren().addAll(qName, qText);
            bubble.getChildren().add(quote);
        }

        Image     img = new Image(new java.io.ByteArrayInputStream(data));
        ImageView iv  = new ImageView(img);
        iv.setPreserveRatio(true);
        iv.setFitWidth(Math.min(320, maxBubbleWidth()));

        ContextMenu cm = new ContextMenu();
        MenuItem miReply = new MenuItem("↩ Antworten");
        miReply.setOnAction(e -> setReplyImage(sender, filename != null ? filename : "Bild"));
        MenuItem copyImg = new MenuItem("Bild kopieren");
        copyImg.setOnAction(e -> {
            ClipboardContent cc = new ClipboardContent();
            cc.putImage(img);
            Clipboard.getSystemClipboard().setContent(cc);
        });
        MenuItem save = new MenuItem("Bild speichern…");
        save.setOnAction(e -> {
            FileChooser fc = new FileChooser();
            fc.setInitialFileName(filename != null ? filename : "image.png");
            File dest = fc.showSaveDialog(stage);
            if (dest != null) try { Files.write(dest.toPath(), data); }
            catch (IOException ex) { alert("Speichern fehlgeschlagen: " + ex.getMessage()); }
        });
        cm.getItems().addAll(miReply, copyImg, save);
        iv.setOnContextMenuRequested(ev -> cm.show(iv, ev.getScreenX(), ev.getScreenY()));
        bubble.setOnContextMenuRequested(ev -> cm.show(bubble, ev.getScreenX(), ev.getScreenY()));

        Label meta = new Label((filename != null ? filename + "  " : "") +
                LocalTime.now().truncatedTo(ChronoUnit.MINUTES));
        meta.getStyleClass().add("msg-meta");

        bubble.getChildren().addAll(iv, meta);
        line.getChildren().add(bubble);
        if (!outgoing) line.getChildren().add(new Region());
        chatBox.getChildren().add(line);
        Platform.runLater(() -> chatScroll.setVvalue(1.0));
    }

    // ═════════════════════════════════════════════════════════════════════
    // CONNECTION
    // ═════════════════════════════════════════════════════════════════════
    private void disconnect() {
        if (connection != null) {
            connection.send("bye");
            connection.close();
            connection = null;
        }
    }

    private void alert(String msg) {
        new Alert(Alert.AlertType.WARNING, msg, ButtonType.OK).showAndWait();
    }

    public static void main(String[] args) { launch(args); }
}
