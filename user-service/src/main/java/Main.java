import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Statement;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/** User service: register, login, logout, and token validation for the other services. */
public class Main {
    static final String DB_URL = env("DB_URL", "jdbc:mysql://127.0.0.1:3307/userdb");
    static final String DB_USER = env("DB_USER", "bookstore");
    static final String DB_PASS = env("DB_PASS", "bookstore");

    static final Gson GSON = new Gson();
    static final SecureRandom RNG = new SecureRandom();
    static final Pattern USERNAME = Pattern.compile("^[A-Za-z0-9_]{3,50}$");
    static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");

    // PBKDF2-HMAC-SHA256 from the JDK: a strong one-way hash with no extra dependency.
    static final int ITERATIONS = 310_000;
    // Verified against when the username doesn't exist, so response time doesn't reveal which usernames are real.
    static final String DUMMY_HASH = hash("dummy-password");

    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(Integer.parseInt(env("PORT", "8001"))), 0);
        route(server, "/register", "POST", Main::register);
        route(server, "/login", "POST", Main::login);
        route(server, "/logout", "POST", Main::logout);
        route(server, "/validate", "GET", Main::validate);
        ensureManager();
        server.setExecutor(Executors.newFixedThreadPool(16));
        server.start();
        System.out.println("User service listening on port " + server.getAddress().getPort());
    }

    // ---------- endpoints ----------

    static Object register(HttpExchange ex, JsonObject body) throws Exception {
        String username = str(body, "username").trim();
        String password = str(body, "password");
        String email = str(body, "email").trim();
        if (!USERNAME.matcher(username).matches())
            throw new HttpError(400, "username must be 3-50 letters, digits or underscores");
        if (password.length() < 8) throw new HttpError(400, "password must be at least 8 characters");
        if (email.length() > 255 || !EMAIL.matcher(email).matches()) throw new HttpError(400, "invalid email address");

        try (Connection c = db(); PreparedStatement st = c.prepareStatement(
                "INSERT INTO users (username, password_hash, email) VALUES (?, ?, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
            st.setString(1, username);
            st.setString(2, hash(password));
            st.setString(3, email);
            st.executeUpdate();
            ResultSet keys = st.getGeneratedKeys();
            keys.next();
            return Map.of("user_id", keys.getInt(1), "username", username, "email", email, "role", "customer");
        } catch (SQLIntegrityConstraintViolationException e) {
            throw new HttpError(409, "username already taken");
        }
    }

    static Object login(HttpExchange ex, JsonObject body) throws Exception {
        String username = str(body, "username").trim();
        String password = str(body, "password");
        try (Connection c = db()) {
            PreparedStatement st = c.prepareStatement(
                    "SELECT id, password_hash, email, role FROM users WHERE username = ?");
            st.setString(1, username);
            ResultSet rs = st.executeQuery();
            boolean found = rs.next();
            if (!verify(password, found ? rs.getString("password_hash") : DUMMY_HASH) || !found)
                throw new HttpError(401, "invalid username or password");

            byte[] raw = new byte[32];
            RNG.nextBytes(raw);
            String token = HexFormat.of().formatHex(raw);
            PreparedStatement ins = c.prepareStatement("INSERT INTO sessions (token, user_id) VALUES (?, ?)");
            ins.setString(1, token);
            ins.setInt(2, rs.getInt("id"));
            ins.executeUpdate();

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("token", token);
            out.put("user_id", rs.getInt("id"));
            out.put("username", username);
            out.put("email", rs.getString("email"));
            out.put("role", rs.getString("role"));
            return out;
        }
    }

    /** Ends the session: the token stops working everywhere immediately. */
    static Object logout(HttpExchange ex, JsonObject body) throws Exception {
        String token = bearer(ex);
        try (Connection c = db(); PreparedStatement st = c.prepareStatement("DELETE FROM sessions WHERE token = ?")) {
            st.setString(1, token);
            if (st.executeUpdate() == 0) throw new HttpError(401, "not logged in");
            return Map.of("ok", true);
        }
    }

    /** Called by clients and by the book/order services to turn a token into a user. */
    static Object validate(HttpExchange ex, JsonObject body) throws Exception {
        String token = bearer(ex);
        try (Connection c = db(); PreparedStatement st = c.prepareStatement(
                "SELECT u.id, u.username, u.email, u.role FROM sessions s JOIN users u ON u.id = s.user_id WHERE s.token = ?")) {
            st.setString(1, token);
            ResultSet rs = st.executeQuery();
            if (!rs.next()) throw new HttpError(401, "invalid or expired session");
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("user_id", rs.getInt("id"));
            out.put("username", rs.getString("username"));
            out.put("email", rs.getString("email"));
            out.put("role", rs.getString("role"));
            return out;
        }
    }

    /** Managers can't sign up through the API; the first one is created here from env vars. */
    static void ensureManager() throws SQLException {
        try (Connection c = db()) {
            ResultSet rs = c.createStatement().executeQuery("SELECT 1 FROM users WHERE role = 'manager' LIMIT 1");
            if (rs.next()) return;
            String username = env("MANAGER_USERNAME", "manager");
            PreparedStatement st = c.prepareStatement(
                    "INSERT INTO users (username, password_hash, email, role) VALUES (?, ?, ?, 'manager')");
            st.setString(1, username);
            st.setString(2, hash(env("MANAGER_PASSWORD", "manager123")));
            st.setString(3, env("MANAGER_EMAIL", "manager@bookstore.local"));
            st.executeUpdate();
            System.out.println("Created manager account '" + username + "'");
        }
    }

    static String bearer(HttpExchange ex) throws HttpError {
        String h = ex.getRequestHeaders().getFirst("Authorization");
        if (h == null || !h.startsWith("Bearer ") || h.length() <= 7) throw new HttpError(401, "missing bearer token");
        return h.substring(7).trim();
    }

    // ---------- password hashing ----------

    static String hash(String password) {
        byte[] salt = new byte[16];
        RNG.nextBytes(salt);
        Base64.Encoder b64 = Base64.getEncoder();
        return "pbkdf2$" + ITERATIONS + "$" + b64.encodeToString(salt) + "$"
                + b64.encodeToString(pbkdf2(password, salt, ITERATIONS));
    }

    static boolean verify(String password, String stored) {
        String[] p = stored.split("\\$");
        if (p.length != 4 || !p[0].equals("pbkdf2")) return false;
        Base64.Decoder b64 = Base64.getDecoder();
        byte[] expected = b64.decode(p[3]);
        return MessageDigest.isEqual(pbkdf2(password, b64.decode(p[2]), Integer.parseInt(p[1])), expected);
    }

    static byte[] pbkdf2(String password, byte[] salt, int iterations) {
        try {
            PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, 256);
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------- plumbing ----------

    interface Handler {
        Object run(HttpExchange ex, JsonObject body) throws Exception;
    }

    static class HttpError extends Exception {
        final int code;

        HttpError(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    /** Registers an exact-path JSON endpoint; errors become {"error": "..."} with a matching status code. */
    static void route(HttpServer server, String path, String method, Handler handler) {
        server.createContext(path, ex -> {
            int code = 200;
            Object out;
            try {
                if (!ex.getRequestURI().getPath().equals(path)) throw new HttpError(404, "not found");
                if (!ex.getRequestMethod().equals(method)) throw new HttpError(405, "method not allowed");
                JsonObject body = new JsonObject();
                String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (!raw.isBlank()) body = JsonParser.parseString(raw).getAsJsonObject();
                out = handler.run(ex, body);
            } catch (HttpError e) {
                code = e.code;
                out = Map.of("error", e.getMessage());
            } catch (JsonParseException | IllegalStateException | UnsupportedOperationException e) {
                code = 400;
                out = Map.of("error", "invalid JSON body");
            } catch (Exception e) {
                e.printStackTrace();
                code = 500;
                out = Map.of("error", "internal server error");
            }
            send(ex, code, out);
        });
    }

    static void send(HttpExchange ex, int code, Object body) throws IOException {
        byte[] bytes = GSON.toJson(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    static String str(JsonObject body, String key) {
        JsonElement e = body.get(key);
        return e == null || e.isJsonNull() ? "" : e.getAsString();
    }

    // ponytail: one connection per request; add a pool (HikariCP) if load ever matters.
    static Connection db() throws SQLException {
        return DriverManager.getConnection(DB_URL, DB_USER, DB_PASS);
    }

    static String env(String key, String fallback) {
        String v = System.getenv(key);
        return v == null || v.isBlank() ? fallback : v;
    }
}
