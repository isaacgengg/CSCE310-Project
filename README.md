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
