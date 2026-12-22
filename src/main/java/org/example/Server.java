package org.example;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

public class Server {

    static final int PORT = 5000;
    static final long LOBBY_MS = 5_000;        // attesa prima di ogni round
    static final long ROUND_TIMEOUT_MS = 90_000;
    static final long BREAK_MS = 6_000;        // pausa tra un round e l'altro

    static final String[] SENTENCES = {
            "La volpe veloce salta sopra il cane pigro.",
            "Java è un linguaggio orientato agli oggetti e multipiattaforma.",
            "Il sole tramonta dietro le montagne mentre il vento soffia piano.",
            "Programmare richiede pazienza, logica e tanta pratica quotidiana.",
            "Nel mezzo del cammin di nostra vita mi ritrovai per una selva oscura.",
            "Quando l'astronauta guardò la Terra dall'oblò, capì che tutti i confini studiati a scuola da lassù non si vedevano affatto.",
            "Il drago si svegliò dopo trecento anni di sonno, sbadigliò, guardò il suo tesoro e si chiese se l'oro fosse ancora di moda.",
            "Alle tre di notte il programmatore trovò finalmente il bug: un punto e virgola che lo fissava innocente da sei lunghissime ore.",
            "Nelle profondità dell'oceano vivono creature che producono la propria luce, come piccole lanterne accese in un mondo senza sole.",
            "Il gatto osservò il bicchiere sul bordo del tavolo, poi guardò il suo padrone negli occhi e, con estrema calma, lo spinse giù.",
            "Nessuna mappa segnava quell'isola, eppure il vecchio capitano giurava di averci bevuto un caffè insieme a un pappagallo filosofo.",
            "Il segreto di una buona pizza non sta soltanto negli ingredienti, ma nella pazienza di lasciare l'impasto riposare tutta la notte.",
            "La città del futuro aveva taxi volanti, robot camerieri e ologrammi ovunque, ma trovare parcheggio restava comunque impossibile.",
            "Ogni stella che vedi stasera ti manda una luce partita molto tempo fa: guardare il cielo è un po' come viaggiare nel passato.",
            "Il mago aprì il suo antico libro degli incantesimi, soffiò via la polvere e scoprì che qualcuno ci aveva scritto la lista della spesa."
    };

    record Result(String player, double wpm, double accuracy, double score) {}

    static class Round {
        final long id;
        final String sentence;
        final long startMs = System.currentTimeMillis();
        final Set<String> pending = ConcurrentHashMap.newKeySet(); // giocatori che devono ancora finire
        final List<Result> results = new CopyOnWriteArrayList<>();

        Round(long id, String sentence, Collection<String> players) {
            this.id = id;
            this.sentence = sentence;
            pending.addAll(players);
        }
    }

    private final Database db;
    private final Map<String, ClientHandler> clients = new ConcurrentHashMap<>();
    private volatile Round round;

    Server(Database db) {
        this.db = db;
    }

    public static void main(String[] args) throws IOException, SQLException {
        Server server = new Server(new Database("speedtype.db"));

        Thread loop = new Thread(server::gameLoop, "game-loop");
        loop.setDaemon(true);
        loop.start();

        try (ServerSocket ss = new ServerSocket(PORT)) {
            System.out.println("Server in ascolto sulla porta " + PORT);
            while (true) {
                Socket s = ss.accept();
                new Thread(server.new ClientHandler(s)).start();
            }
        }
    }

    // ---------- ciclo di gioco ----------

    private void gameLoop() {
        try {
            while (true) {
                while (clients.size() < 2) Thread.sleep(500);
                broadcast("LOBBY\tPartita tra " + LOBBY_MS / 1000 + " secondi...");
                Thread.sleep(LOBBY_MS);
                if (clients.size() >= 2) playRound();
                Thread.sleep(BREAK_MS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void playRound() throws InterruptedException {
        String sentence = SENTENCES[ThreadLocalRandom.current().nextInt(SENTENCES.length)];
        long id = db.newRound(sentence);
        List<String> players = new ArrayList<>(clients.keySet());
        Round r = new Round(id, sentence, players);
        round = r;

        broadcast("START\t" + id + "\t" + sentence + "\t" + String.join(",", players));

        long deadline = r.startMs + ROUND_TIMEOUT_MS;
        while (!r.pending.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(200);
        }
        round = null;

        List<Result> ranking = new ArrayList<>(r.results);
        ranking.sort(Comparator.comparingDouble(Result::score).reversed());
        db.saveResults(id, ranking);

        for (Result res : ranking) {
            broadcast("RANK\t" + res.player() + "\t" + fmt(res.wpm()) + "\t"
                    + fmt(res.accuracy()) + "\t" + fmt(res.score()));
        }
        for (String row : db.leaderboard()) {
            broadcast("TOP\t" + row);
        }
        broadcast("ROUND_END");
    }

    private void broadcast(String msg) {
        for (ClientHandler c : clients.values()) c.send(msg);
    }

    static String fmt(double d) {
        return String.format(Locale.US, "%.1f", d);
    }

    static int parse(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // ---------- gestione di un client ----------

    class ClientHandler implements Runnable {
        private final Socket socket;
        private volatile PrintWriter out;
        private String name;

        ClientHandler(Socket socket) {
            this.socket = socket;
        }

        @Override
        public void run() {
            try (socket) {
                out = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
                BufferedReader in = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                String line;
                while ((line = in.readLine()) != null) {
                    handle(line.split("\t", -1));
                }
            } catch (IOException ignored) {
                // connessione chiusa dal client
            } finally {
                disconnect();
            }
        }

        private void handle(String[] p) {
            switch (p[0]) {
                case "LOGIN"    -> login(p.length > 1 ? p[1] : "");
                case "PROGRESS" -> progress(p.length > 1 ? parse(p[1]) : 0);
                case "FINISH"   -> finish(p.length > 1 ? p[1] : "");
            }
        }

        private void login(String n) {
            if (name != null) return;
            if (!n.matches("[\\p{L}0-9_]{2,15}")) {
                send("ERROR\tNome non valido (2-15 caratteri: lettere, numeri, _)");
                return;
            }
            if (clients.putIfAbsent(n, this) != null) {
                send("ERROR\tNome già in uso");
                return;
            }
            name = n;
            db.addPlayer(n);
            send("WELCOME\t" + n);
            if (round != null) send("LOBBY\tRound in corso: parteciperai dal prossimo");
        }

        private void progress(int chars) {
            Round r = round;
            if (r == null || name == null || !r.pending.contains(name)) return;
            int c = Math.min(Math.max(chars, 0), r.sentence.length());
            broadcast("PROGRESS\t" + name + "\t" + c + "\t" + r.sentence.length());
        }

        private void finish(String typed) {
            Round r = round;
            if (r == null || name == null || !r.pending.remove(name)) return;

            String target = r.sentence;
            double seconds = Math.max(1.0, (System.currentTimeMillis() - r.startMs) / 1000.0);

            int correct = 0;
            for (int i = 0; i < Math.min(typed.length(), target.length()); i++) {
                if (typed.charAt(i) == target.charAt(i)) correct++;
            }
            double accuracy = 100.0 * correct / Math.max(typed.length(), target.length());
            double wpm = (target.length() / 5.0) / (seconds / 60.0);
            double score = wpm * accuracy / 100.0;

            r.results.add(new Result(name, wpm, accuracy, score));
            send("YOU\t" + fmt(wpm) + "\t" + fmt(accuracy));
            broadcast("PROGRESS\t" + name + "\t" + target.length() + "\t" + target.length());
        }

        private void disconnect() {
            if (name == null) return;
            clients.remove(name, this);
            Round r = round;
            if (r != null) r.pending.remove(name); // non bloccare il round se cade la connessione
        }

        synchronized void send(String msg) {
            if (out != null) out.println(msg);
        }
    }

    // ---------- database SQLite ----------

    static class Database {
        private final Connection conn;

        Database(String file) throws SQLException {
            conn = DriverManager.getConnection("jdbc:sqlite:" + file);
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE IF NOT EXISTS players (" +
                        "name TEXT PRIMARY KEY, created_at TEXT DEFAULT CURRENT_TIMESTAMP)");
                st.execute("CREATE TABLE IF NOT EXISTS rounds (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT, sentence TEXT NOT NULL, " +
                        "started_at TEXT DEFAULT CURRENT_TIMESTAMP)");
                st.execute("CREATE TABLE IF NOT EXISTS results (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                        "round_id INTEGER NOT NULL REFERENCES rounds(id), " +
                        "player TEXT NOT NULL, wpm REAL, accuracy REAL, score REAL, position INTEGER)");
            }
        }

        synchronized void addPlayer(String name) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR IGNORE INTO players(name) VALUES (?)")) {
                ps.setString(1, name);
                ps.executeUpdate();
            } catch (SQLException e) {
                e.printStackTrace();
            }
        }

        synchronized long newRound(String sentence) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO rounds(sentence) VALUES (?)", Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, sentence);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (keys.next()) {
                        return keys.getLong(1);
                    }
                    return -1;
                }
            } catch (SQLException e) {
                e.printStackTrace();
                return -1;
            }
        }

        synchronized void saveResults(long roundId, List<Result> ranking) {
            String sql = "INSERT INTO results(round_id, player, wpm, accuracy, score, position) " +
                    "VALUES (?,?,?,?,?,?)";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                int pos = 1;
                for (Result r : ranking) {
                    ps.setLong(1, roundId);
                    ps.setString(2, r.player());
                    ps.setDouble(3, r.wpm());
                    ps.setDouble(4, r.accuracy());
                    ps.setDouble(5, r.score());
                    ps.setInt(6, pos++);
                    ps.addBatch();
                }
                ps.executeBatch();
            } catch (SQLException e) {
                e.printStackTrace();
            }
        }

        /** Righe "nome\tmediaPunteggio\tround" dei migliori 5 giocatori. */
        synchronized List<String> leaderboard() {
            List<String> out = new ArrayList<>();
            String sql = "SELECT player, ROUND(AVG(score), 1), COUNT(*) FROM results " +
                    "GROUP BY player ORDER BY AVG(score) DESC LIMIT 5";
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    out.add(rs.getString(1) + "\t" + rs.getDouble(2) + "\t" + rs.getInt(3));
                }
            } catch (SQLException e) {
                e.printStackTrace();
            }
            return out;
        }
    }
}