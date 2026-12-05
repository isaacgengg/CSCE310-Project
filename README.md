# Online Bookstore (CSCE 310)

Client/server bookstore: three REST services and two JavaFX desktop clients.

| Component | Tech | Port | Storage |
|---|---|---|---|
| User service | Java `HttpServer` | 8001 | MySQL `userdb` |
| Book service | Python Flask | 8002 | MongoDB `bookdb` |
| Order service | Python Flask | 8003 | MySQL `orderdb` |
| Customer app | JavaFX | – | – |
| Manager app | JavaFX | – | – |

## Running

### 1. Databases

```bash
docker compose up -d
```

MySQL is exposed on **3307** (user `bookstore` / `bookstore`), MongoDB on **27017**.
The schema in `db/init.sql` is applied on the first start. To reset everything: `docker compose down -v`.

### 2. User service (Java, port 8001)

Requires JDK 21 and Maven.

```bash
cd user-service
mvn package
java -jar target/user-service.jar
```

On first start it creates a manager account **manager / manager123**
(override with `MANAGER_USERNAME`, `MANAGER_PASSWORD`, `MANAGER_EMAIL`). Customers sign up through the app.

| Method | Path | Auth | Purpose |
|---|---|---|---|
| POST | `/register` | – | `{username, password, email}` → new customer |
| POST | `/login` | – | `{username, password}` → `{token, user_id, username, email, role}` |
| POST | `/logout` | Bearer | Deletes the session |
| GET | `/validate` | Bearer | Token → `{user_id, username, email, role}` (used by the other services) |

Passwords are hashed with salted PBKDF2-HMAC-SHA256 (310k iterations) from the JDK.
Sessions live in MySQL until logout, so a token stays valid until the user logs out.
