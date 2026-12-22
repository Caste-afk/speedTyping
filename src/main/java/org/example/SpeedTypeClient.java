package org.example;

import javafx.animation.PauseTransition;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.scene.text.Font;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;
import javafx.stage.Stage;
import javafx.util.Duration;

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

public class SpeedTypeClient extends Application {

    private static final int PORT = 5000;

    private Stage stage;
    private NetClient net;
    private String me;
    private boolean inGame = false;
    private boolean typing = false;
    private String sentence = "";
    private int lastSent = -1;

    // modalità offline
    private boolean offline = false;
    private Server.Database offlineDb;
    private PauseTransition offlineTimer; // conto alla rovescia oppure tempo massimo
    private long roundId, roundStartMs;
    private Button nextButton;

    private final Map<String, ProgressBar> bars = new LinkedHashMap<>();
    private final List<String[]> rankRows = new ArrayList<>();
    private final List<String[]> topRows = new ArrayList<>();

    // schermata di login
    private TextField hostField, nameField;
    private Label loginError;

    // schermata di gioco
    private Label status;
    private TextFlow sentenceFlow;
    private TextField input;
    private VBox playersBox, resultsBox;

    // ---------- login ----------

    @Override
    public void start(Stage primary) {
        stage = primary;

        showLogin();
        stage.show();
    }

    private void showLogin() {
        stopOfflineTimer();
        offline = false;
        inGame = false;
        typing = false;

        hostField = new TextField(hostField == null ? "localhost" : hostField.getText());
        nameField = new TextField(me == null ? "" : me);
        nameField.setPromptText("Il tuo nome (2-15 caratteri)");
        loginError = new Label();
        loginError.setStyle("-fx-text-fill: crimson;");

        Button enter = new Button("Entra in partita");
        enter.setDefaultButton(true);
        enter.setOnAction(e -> connect());

        Button solo = new Button("Gioca offline");
        solo.setOnAction(e -> startOffline());

        VBox box = new VBox(10,
                new Label("Indirizzo del server (IP del PC che ospita):"), hostField,
                new Label("Nome giocatore:"), nameField,
                new HBox(10, enter, solo), loginError);
        box.setPadding(new Insets(20));

        stage.setTitle("SpeedType LAN");
        stage.setScene(new Scene(box, 420, 320));
    }

    private void connect() {
        String host = hostField.getText().trim();
        String name = nameField.getText().trim();
        loginError.setText("");
        if (net != null) {
            net.close();
            net = null;
        }
        try {
            me = name;
            NetClient client = new NetClient(host, PORT);
            net = client;
            client.start(msg -> Platform.runLater(() -> {
                if (net != client) return;
                onMessage(msg);
            }));
            client.send("LOGIN", name);
        } catch (IOException ex) {
            loginError.setText("Impossibile connettersi a " + host + ":" + PORT);
        }
    }

    // ---------- modalità offline ----------

    private void startOffline() {
        String name = nameField.getText().trim();
        if (name.isEmpty()) name = "Giocatore";
        if (!name.matches("[\\p{L}0-9_]{2,15}")) {
            loginError.setText("Nome non valido (2-15 caratteri: lettere, numeri, _)");
            return;
        }
        if (net != null) {
            net.close();
            net = null;
        }
        try {
            // database separato, per non mescolarsi con la classifica del server
            if (offlineDb == null) offlineDb = new Server.Database("speedtype-offline.db");
        } catch (SQLException ex) {
            loginError.setText("Impossibile aprire il database offline");
            return;
        }
        me = name;
        offline = true;
        offlineDb.addPlayer(me);
        showGame();
        prepareOfflineRound();
    }

    private void prepareOfflineRound() {
        stopOfflineTimer();
        nextButton.setDisable(true);
        input.setDisable(true);
        resultsBox.getChildren().clear();
        sentenceFlow.getChildren().clear();
        status.setText("Preparati, si parte tra 3 secondi...");

        offlineTimer = new PauseTransition(Duration.seconds(3));
        offlineTimer.setOnFinished(e -> startOfflineRound());
        offlineTimer.play();
    }

    private void startOfflineRound() {
        String text = Server.SENTENCES[ThreadLocalRandom.current().nextInt(Server.SENTENCES.length)];
        roundId = offlineDb.newRound(text);
        roundStartMs = System.currentTimeMillis();
        startRound(text, me);

        offlineTimer = new PauseTransition(Duration.millis(Server.ROUND_TIMEOUT_MS));
        offlineTimer.setOnFinished(e -> endOfflineRound(null));
        offlineTimer.play();
    }

    /** typed è null se il tempo è scaduto. */
    private void endOfflineRound(String typed) {
        stopOfflineTimer();

        if (typed != null) {
            // stesso calcolo del server
            double seconds = Math.max(1.0, (System.currentTimeMillis() - roundStartMs) / 1000.0);
            double accuracy = 100.0 * correctChars(typed) / sentence.length();
            double wpm = (sentence.length() / 5.0) / (seconds / 60.0);
            double score = wpm * accuracy / 100.0;

            offlineDb.saveResults(roundId, List.of(new Server.Result(me, wpm, accuracy, score)));
            rankRows.add(new String[]{me, Server.fmt(wpm), Server.fmt(accuracy), Server.fmt(score)});
        }

        for (String row : offlineDb.leaderboard()) topRows.add(row.split("\t"));
        showResults();
        nextButton.setDisable(false);
        nextButton.requestFocus();
    }

    private void stopOfflineTimer() {
        if (offlineTimer != null) {
            offlineTimer.stop();
            offlineTimer = null;
        }
    }

    @Override
    public void stop() {
        if (net != null) {
            net.close();
            net = null;
        }
    }

    // ---------- messaggi dal server (thread JavaFX) ----------

    private void onMessage(String[] p) {
        switch (p[0]) {
            case "WELCOME"    -> showGame();
            case "ERROR"      -> { if (inGame) status.setText(p[1]); else loginError.setText(p[1]); }
            case "LOBBY"      -> { if (inGame) status.setText(p[1]); }
            case "START"      -> { if (p.length >= 3) startRound(p[2], p.length > 3 ? p[3] : ""); }
            case "PROGRESS"   -> updateBar(p[1], parse(p[2]), parse(p[3]));
            case "YOU"        -> status.setText("Il tuo risultato: " + p[1] + " WPM, precisione "
                    + p[2] + "%. In attesa degli altri...");
            case "RANK"       -> rankRows.add(Arrays.copyOfRange(p, 1, p.length));
            case "TOP"        -> topRows.add(Arrays.copyOfRange(p, 1, p.length));
            case "ROUND_END"  -> showResults();
            case "DISCONNECTED" -> {
                if (inGame) status.setText("Connessione persa con il server");
                else loginError.setText("Connessione persa");
            }
        }
    }

    // ---------- UI di gioco ----------

    private void showGame() {
        inGame = true;

        status = new Label("In attesa di giocatori...");
        status.setStyle("-fx-font-size: 16px; -fx-font-weight: bold;");

        sentenceFlow = new TextFlow();
        sentenceFlow.setLineSpacing(4);

        input = new TextField();
        input.setDisable(true);
        input.setFont(Font.font("Monospaced", 18));
        input.setPromptText("Scrivi qui...");
        input.textProperty().addListener((obs, oldV, newV) -> onTyped(oldV, newV));

        resultsBox = new VBox(4);

        VBox center = new VBox(14, sentenceFlow, input, resultsBox);
        if (offline) {
            nextButton = new Button("Nuovo round");
            nextButton.setDefaultButton(true);
            nextButton.setOnAction(e -> prepareOfflineRound());
            Button menu = new Button("Torna al menu");
            menu.setOnAction(e -> showLogin());
            center.getChildren().add(new HBox(10, nextButton, menu));
        }
        center.setPadding(new Insets(20));

        playersBox = new VBox(8);
        playersBox.setPadding(new Insets(20));

        BorderPane root = new BorderPane();
        BorderPane.setMargin(status, new Insets(15, 20, 0, 20));
        root.setTop(status);
        root.setCenter(center);
        root.setRight(playersBox);

        stage.setTitle((offline ? "SpeedType offline - " : "SpeedType LAN - ") + me);
        stage.setScene(new Scene(root, 900, 520));
    }

    private void startRound(String text, String names) {
        sentence = text;
        typing = true;
        lastSent = -1;
        rankRows.clear();
        topRows.clear();
        bars.clear();
        playersBox.getChildren().clear();
        resultsBox.getChildren().clear();

        if (!names.isEmpty()) {
            for (String n : names.split(",")) addPlayerBar(n);
        }

        input.clear();
        input.setDisable(false);
        input.requestFocus();
        renderSentence("");
        status.setText("VIA! Scrivi la frase il più velocemente possibile");
    }

    private void onTyped(String oldV, String newV) {
        if (!typing) return;
        if (newV.length() > sentence.length()) {
            input.setText(oldV);
            return;
        }

        renderSentence(newV);

        int correct = correctChars(newV);
        if (correct != lastSent) {
            lastSent = correct;
            if (offline) updateBar(me, correct, sentence.length());
            else net.send("PROGRESS", String.valueOf(correct));
        }

        if (newV.length() == sentence.length()) {
            typing = false;
            input.setDisable(true);
            if (offline) {
                updateBar(me, sentence.length(), sentence.length());
                endOfflineRound(newV);
            } else {
                net.send("FINISH", newV);
                status.setText("Frase completata! In attesa degli altri...");
            }
        }
    }

    private void showResults() {
        typing = false;
        input.setDisable(true);
        resultsBox.getChildren().clear();

        Label title = new Label("Classifica del round");
        title.setStyle("-fx-font-weight: bold;");
        resultsBox.getChildren().add(title);

        if (rankRows.isEmpty()) {
            resultsBox.getChildren().add(new Label("Nessun giocatore ha completato la frase."));
        }
        int pos = 1;
        for (String[] r : rankRows) {
            resultsBox.getChildren().add(new Label(pos++ + ". " + r[0] + " — " + r[1] + " WPM, "
                    + r[2] + "% precisione, punteggio " + r[3]));
        }

        Label top = new Label("Classifica generale (media punteggio)");
        top.setStyle("-fx-font-weight: bold;");
        resultsBox.getChildren().add(top);
        for (String[] t : topRows) {
            resultsBox.getChildren().add(new Label(t[0] + " — media " + t[1]
                    + " su " + t[2] + " round"));
        }

        status.setText(offline ? "Round terminato. Premi Invio per giocarne un altro"
                : "Prossimo round a breve...");
    }

    // ---------- helper UI ----------

    private void renderSentence(String typed) {
        sentenceFlow.getChildren().clear();
        for (int i = 0; i < sentence.length(); i++) {
            Text t = new Text(String.valueOf(sentence.charAt(i)));
            t.setFont(Font.font("Monospaced", 22));
            if (i < typed.length()) {
                t.setFill(typed.charAt(i) == sentence.charAt(i) ? Color.FORESTGREEN : Color.CRIMSON);
            } else if (i == typed.length()) {
                t.setFill(Color.BLACK);
                t.setUnderline(true);
            } else {
                t.setFill(Color.GRAY);
            }
            sentenceFlow.getChildren().add(t);
        }
    }

    private int correctChars(String typed) {
        int n = 0;
        for (int i = 0; i < typed.length(); i++) {
            if (typed.charAt(i) == sentence.charAt(i)) n++;
        }
        return n;
    }

    private void addPlayerBar(String name) {
        ProgressBar bar = new ProgressBar(0);
        bar.setPrefWidth(220);
        Label label = new Label(name.equals(me) ? name + " (tu)" : name);
        label.setMinWidth(110);
        playersBox.getChildren().add(new HBox(8, label, bar));
        bars.put(name, bar);
    }

    private void updateBar(String name, int chars, int total) {
        ProgressBar bar = bars.get(name);
        if (bar != null && total > 0) bar.setProgress((double) chars / total);
    }

    private static int parse(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // ---------- networking ----------

    private static class NetClient {
        private final Socket socket;
        private final PrintWriter out;
        private final BufferedReader in;

        NetClient(String host, int port) throws IOException {
            socket = new Socket(host, port);
            out = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
            in = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        }

        void start(Consumer<String[]> onMessage) {
            Thread reader = new Thread(() -> {
                try {
                    String line;
                    while ((line = in.readLine()) != null) {
                        onMessage.accept(line.split("\t", -1));
                    }
                } catch (IOException ignored) {
                    // connessione chiusa
                } finally {
                    onMessage.accept(new String[]{"DISCONNECTED"});
                }
            });
            reader.setDaemon(true);
            reader.start();
        }

        synchronized void send(String... fields) {
            out.println(String.join("\t", fields));
        }

        void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // già chiuso
            }
        }
    }

    public static void main(String[] args) {
        launch(args);
    }
}