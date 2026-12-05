# Online Bookstore (CSCE 310)

Client/server bookstore: three REST services and two JavaFX desktop clients.

- **Demo video (user acceptance testing):** <https://youtu.be/y2Fr9e9QSu4>
- **Report:** [`docs/REPORT.pdf`](docs/REPORT.pdf) (database design, REST API, screenshots, architecture and classes)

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

### 3. Python services (book + order)

```bash
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
```

### Book service (Flask, port 8002)

```bash
.venv/bin/python book-service/app.py
```

Seeds 20 books into MongoDB on first start. Every endpoint needs `Authorization: Bearer <token>`.

| Method | Path | Role | Purpose |
|---|---|---|---|
| GET | `/books?q=keyword` | any | Case-insensitive match on title **or** author; includes avg rating |
| GET | `/books/<id>` | any | One book with its reviews |
| POST | `/books` | manager | `{title, author, price, copies}` |
| PUT | `/books/<id>` | manager | Any subset of those fields |
| POST | `/books/<id>/reviews` | customer | `{rating: 1-5, comment}`; one review per customer per book |
| POST | `/internal/reserve`, `/internal/release` | `X-Internal-Key` | Stock changes, called only by the order service |

Environment: `MONGO_URL`, `USER_SERVICE_URL`, `INTERNAL_KEY` (must match the order service), `PORT`.

### Order service (Flask, port 8003)

```bash
.venv/bin/python order-service/app.py
```

| Method | Path | Role | Purpose |
|---|---|---|---|
| POST | `/orders` | customer | `{items: [{book_id, qty}]}` → order + bill; stock reserved atomically |
| GET | `/orders/mine` | customer | Your order history |
| GET | `/orders/<id>/bill` | owner or manager | Bill as HTML |
| GET | `/orders?status=` | manager | All orders, optionally `Pending` / `Paid` |
| PUT | `/orders/<id>/status` | manager | `{status: "Paid"}` |
| GET | `/reports/sales?from=&to=` | manager | Orders, revenue and paid revenue for a date range |
| GET | `/reports/bestsellers?from=&to=&limit=` | manager | Books ranked by copies sold |

Bills are saved to `order-service/bills/order_<id>.html` and rewritten when the payment status changes.
They're also emailed to the customer. By default mail goes to the **Mailpit** container, so you can read it at
<http://localhost:8025>. For real email, set `SMTP_HOST`, `SMTP_PORT`, `SMTP_USER`, `SMTP_PASSWORD` and `SMTP_FROM`
(for example Gmail: `smtp.gmail.com`, `587`, plus an app password). Set `SMTP_HOST=""` to turn email off.

Environment: `MYSQL_HOST`, `MYSQL_PORT`, `MYSQL_USER`, `MYSQL_PASSWORD`, `USER_SERVICE_URL`, `BOOK_SERVICE_URL`, `INTERNAL_KEY`, `BILLS_DIR`, `PORT`.

### Smoke test

With all three services running:

```bash
.venv/bin/python test_flow.py
```

### 4. Desktop apps (JavaFX)

Requires JDK 21 and Maven; JavaFX itself is downloaded by Maven. With the services running:

```bash
cd clients
mvn javafx:run@customer   # customer app
mvn javafx:run@manager    # manager app (log in as manager / manager123)
```

**Customer app:** create an account or log in; search by title or author; select one or more books (Ctrl/Shift-click)
and add them to the cart; place the order and see the bill; browse **My Orders**; read and write **Reviews**.

**Manager app:** see all orders, filter by status, mark them **Paid** or **Pending**, and view or print any bill;
add books or edit title, author, price and copies; run **Reports** for a date range (revenue and best sellers).

Each app only accepts its own role. All network calls run in the background (`HttpClient.sendAsync`),
so the window never freezes. Service URLs can be overridden with `USER_SERVICE_URL`, `BOOK_SERVICE_URL` and `ORDER_SERVICE_URL`.

## Requirements map

| Requirement | Where |
|---|---|
| FR1–FR3 login, session until logout, sign-up | user service, `Ui.login` |
| FR4–FR5 search title/author, list title/author/price | book service `GET /books`, customer Search tab |
| FR6–FR7 multi-select, one-transaction order | customer Search + Cart tabs, order service `POST /orders` |
| FR8–FR9 detailed bill saved as HTML | order service `render_bill` / `save_bill` |
| FR10 bill emailed | order service `email_bill` (Mailpit by default) |
| FR11–FR14 separate manager app, orders, payment status, books | manager app, manager-only endpoints |
| N1 < 500 ms | login ~315 ms (deliberate hashing cost), everything else < 120 ms locally |
| N2 non-blocking UI | `Api.send` uses `sendAsync`; results applied with `Platform.runLater` |
| N3 hashed passwords | PBKDF2-HMAC-SHA256, 310k iterations, per-user salt |
| N4–N5 tokens, own data only, role separation | `require(...)` in each Flask service; `/orders/mine` scoped to the token |
| Extra credit | sign-up, email, order history, reviews and ratings, sales reports, JavaFX |
