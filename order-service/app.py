"""Order service: orders, bills, and payment status, backed by MySQL."""
import html
import os
import smtplib
import threading
from collections import defaultdict
from datetime import date, datetime, timedelta
from decimal import Decimal
from email.message import EmailMessage
from functools import wraps
from pathlib import Path
from string import Template

import pymysql
import requests
from flask import Flask, g, jsonify, request
from werkzeug.exceptions import BadRequest, HTTPException, NotFound

USER_SERVICE = os.environ.get("USER_SERVICE_URL", "http://127.0.0.1:8001")
BOOK_SERVICE = os.environ.get("BOOK_SERVICE_URL", "http://127.0.0.1:8002")
INTERNAL_KEY = os.environ.get("INTERNAL_KEY", "dev-internal-key")
BILLS_DIR = Path(os.environ.get("BILLS_DIR", Path(__file__).parent / "bills"))
# Defaults point at the Mailpit container from docker-compose. Set SMTP_HOST="" to turn email off.
SMTP_HOST = os.environ.get("SMTP_HOST", "127.0.0.1")
SMTP_PORT = int(os.environ.get("SMTP_PORT", 1025))
SMTP_USER = os.environ.get("SMTP_USER", "")
SMTP_PASSWORD = os.environ.get("SMTP_PASSWORD", "")
SMTP_FROM = os.environ.get("SMTP_FROM", "Online Bookstore <orders@bookstore.local>")
app = Flask(__name__)


def db():
    # TIMESTAMPs are stored in UTC; show and compare them in this machine's local time (DST-aware per connection).
    offset = datetime.now().astimezone().strftime("%z")
    return pymysql.connect(
        init_command=f"SET time_zone = '{offset[:3]}:{offset[3:]}'",
        host=os.environ.get("MYSQL_HOST", "127.0.0.1"),
        port=int(os.environ.get("MYSQL_PORT", 3307)),
        user=os.environ.get("MYSQL_USER", "bookstore"),
        password=os.environ.get("MYSQL_PASSWORD", "bookstore"),
        database="orderdb",
        cursorclass=pymysql.cursors.DictCursor,
    )


# ---------- helpers ----------

@app.errorhandler(HTTPException)
def http_error(e):
    return jsonify(error=e.description), e.code


# ponytail: same 20 lines as the book service, copied on purpose so each service deploys on its own.
def require(*roles):
    """Checks the bearer token with the user service; the user lands in g.user."""
    def deco(fn):
        @wraps(fn)
        def wrapper(*args, **kwargs):
            auth = request.headers.get("Authorization", "")
            if not auth.startswith("Bearer "):
                return jsonify(error="missing bearer token"), 401
            try:
                r = requests.get(f"{USER_SERVICE}/validate", headers={"Authorization": auth}, timeout=3)
            except requests.RequestException:
                return jsonify(error="user service unavailable"), 503
            if r.status_code != 200:
                return jsonify(error="invalid or expired session"), 401
            g.user = r.json()
            if g.user["role"] not in roles:
                return jsonify(error=f"{g.user['role']}s are not allowed to do this"), 403
            return fn(*args, **kwargs)
        return wrapper
    return deco


def body():
    data = request.get_json(silent=True)
    if not isinstance(data, dict):
        raise BadRequest("expected a JSON object body")
    return data


def book_service(path, items):
    return requests.post(f"{BOOK_SERVICE}{path}", json={"items": items},
                         headers={"X-Internal-Key": INTERNAL_KEY}, timeout=5)


def load_orders(where="", params=()):
    """Orders (newest first) with their line items. `where` is always a fixed string from this file."""
    with db() as conn, conn.cursor() as cur:
        cur.execute(f"SELECT * FROM orders {where} ORDER BY id DESC", params)
        orders = cur.fetchall()
        items = defaultdict(list)
        if orders:
            ids = [o["id"] for o in orders]
            cur.execute(f"SELECT * FROM order_items WHERE order_id IN ({','.join(['%s'] * len(ids))}) ORDER BY id", ids)
            for it in cur.fetchall():
                items[it["order_id"]].append({
                    "book_id": it["book_id"], "title": it["title"], "author": it["author"],
                    "price": float(it["price"]), "qty": it["qty"], "subtotal": float(it["price"] * it["qty"]),
                })
    return [{
        "id": o["id"], "user_id": o["user_id"], "username": o["username"], "email": o["email"],
        "total": float(o["total"]), "status": o["status"],
        "created_at": o["created_at"].isoformat(sep=" ", timespec="seconds"),
        "items": items[o["id"]],
    } for o in orders]


def load_order(order_id):
    found = load_orders("WHERE id = %s", (order_id,))
    if not found:
        raise NotFound("order not found")
    return found[0]


# ---------- bill ----------

BILL = Template("""<!DOCTYPE html>
<html><head><meta charset="utf-8"><title>Bill #$id</title>
<style>
  body { font-family: Georgia, serif; max-width: 680px; margin: 40px auto; color: #222; }
  h1 { margin-bottom: 0; } .muted { color: #666; }
  table { width: 100%; border-collapse: collapse; margin-top: 24px; }
  th, td { padding: 8px; border-bottom: 1px solid #ddd; text-align: left; }
  td.num, th.num { text-align: right; } tfoot td { font-weight: bold; border-top: 2px solid #222; }
</style></head>
<body>
  <h1>Online Bookstore</h1>
  <p class="muted">Bill for order #$id &middot; $created_at</p>
  <p><strong>Customer:</strong> $username &lt;$email&gt;<br>
     <strong>Payment status:</strong> $status</p>
  <table>
    <thead><tr><th>Title</th><th>Author</th><th class="num">Price</th><th class="num">Qty</th><th class="num">Subtotal</th></tr></thead>
    <tbody>$rows</tbody>
    <tfoot><tr><td colspan="4">Total due</td><td class="num">$$$total</td></tr></tfoot>
  </table>
</body></html>
""")


def render_bill(order):
    esc = lambda v: html.escape(str(v))
    rows = "".join(
        f"<tr><td>{esc(i['title'])}</td><td>{esc(i['author'])}</td><td class='num'>${i['price']:.2f}</td>"
        f"<td class='num'>{i['qty']}</td><td class='num'>${i['subtotal']:.2f}</td></tr>"
        for i in order["items"]
    )
    return BILL.substitute(id=order["id"], created_at=esc(order["created_at"]), username=esc(order["username"]),
                           email=esc(order["email"]), status=esc(order["status"]), rows=rows,
                           total=f"{order['total']:.2f}")


def save_bill(order):
    """FR9: every bill is kept as an HTML file the manager can print."""
    BILLS_DIR.mkdir(parents=True, exist_ok=True)
    path = BILLS_DIR / f"order_{order['id']}.html"
    path.write_text(render_bill(order), encoding="utf-8")
    return path


def email_bill(order, bill_html):
    """FR10: mail the bill to the customer. Runs in the background so a slow mail server can't delay checkout."""
    if not SMTP_HOST:
        return
    msg = EmailMessage()
    msg["Subject"] = f"Your Online Bookstore bill (order #{order['id']})"
    msg["From"] = SMTP_FROM
    msg["To"] = order["email"]
    msg.set_content(f"Thanks for your order #{order['id']}. Total due: ${order['total']:.2f}. "
                    "Your bill is attached as HTML.")
    msg.add_alternative(bill_html, subtype="html")

    def send():
        try:
            with smtplib.SMTP(SMTP_HOST, SMTP_PORT, timeout=10) as smtp:
                if SMTP_USER:  # real providers (e.g. Gmail on 587) need TLS + login; Mailpit needs neither
                    smtp.starttls()
                    smtp.login(SMTP_USER, SMTP_PASSWORD)
                smtp.send_message(msg)
        except Exception as e:  # the order is already placed; a failed email must not undo it
            app.logger.warning("could not email bill for order %s: %s", order["id"], e)

    threading.Thread(target=send, daemon=True).start()


# ---------- customer endpoints ----------

@app.post("/orders")
@require("customer")
def create_order():
    """FR6-FR8: buy one or more books in one transaction. Prices come from the book service, never the client."""
    items = body().get("items")
    if not isinstance(items, list) or not 1 <= len(items) <= 100:
        raise BadRequest("items must be a list of 1-100 books")
    qty_by_book = defaultdict(int)  # the same book listed twice becomes one line
    for it in items:
        book_id, qty = (it.get("book_id"), it.get("qty")) if isinstance(it, dict) else (None, None)
        if not isinstance(book_id, str) or isinstance(qty, bool) or not isinstance(qty, int) or qty < 1:
            raise BadRequest("each item needs a book_id and a positive whole qty")
        qty_by_book[book_id] += qty
    wanted = [{"book_id": b, "qty": q} for b, q in qty_by_book.items()]

    try:
        r = book_service("/internal/reserve", wanted)
    except requests.RequestException:
        return jsonify(error="book service unavailable"), 503
    if r.status_code != 200:
        return jsonify(error=r.json().get("error", "could not reserve books")), r.status_code
    lines = r.json()["items"]
    total = sum(Decimal(str(l["price"])) * l["qty"] for l in lines)

    try:
        with db() as conn, conn.cursor() as cur:
            cur.execute("INSERT INTO orders (user_id, username, email, total) VALUES (%s, %s, %s, %s)",
                        (g.user["user_id"], g.user["username"], g.user["email"], total))
            order_id = cur.lastrowid
            cur.executemany(
                "INSERT INTO order_items (order_id, book_id, title, author, price, qty) VALUES (%s, %s, %s, %s, %s, %s)",
                [(order_id, l["book_id"], l["title"], l["author"], Decimal(str(l["price"])), l["qty"]) for l in lines])
            conn.commit()
    except Exception:
        book_service("/internal/release", wanted)  # don't lose the stock we took
        raise

    order = load_order(order_id)
    path = save_bill(order)
    email_bill(order, path.read_text(encoding="utf-8"))
    order["bill_file"] = str(path)
    return jsonify(order), 201


@app.get("/orders/mine")
@require("customer")
def my_orders():
    """Extra credit: order history. Always filtered by the token's user, never a client-supplied id (N5)."""
    return jsonify(load_orders("WHERE user_id = %s", (g.user["user_id"],)))


@app.get("/orders/<int:order_id>/bill")
@require("customer", "manager")
def bill(order_id):
    order = load_order(order_id)
    if g.user["role"] == "customer" and order["user_id"] != g.user["user_id"]:
        raise NotFound("order not found")  # 404, not 403, so customers can't probe other people's order ids
    return render_bill(order), 200, {"Content-Type": "text/html; charset=utf-8"}


# ---------- manager endpoints ----------

STATUSES = ("Pending", "Paid")


@app.get("/orders")
@require("manager")
def all_orders():
    """FR12: every order in the system, optionally filtered with ?status=Pending|Paid."""
    status = request.args.get("status")
    if status:
        if status not in STATUSES:
            raise BadRequest(f"status must be one of {', '.join(STATUSES)}")
        return jsonify(load_orders("WHERE status = %s", (status,)))
    return jsonify(load_orders())


@app.put("/orders/<int:order_id>/status")
@require("manager")
def set_status(order_id):
    """FR13: e.g. Pending -> Paid. The saved bill is rewritten so a reprint shows the new status."""
    status = body().get("status")
    if status not in STATUSES:
        raise BadRequest(f"status must be one of {', '.join(STATUSES)}")
    with db() as conn, conn.cursor() as cur:
        cur.execute("UPDATE orders SET status = %s WHERE id = %s", (status, order_id))
        conn.commit()
    order = load_order(order_id)  # 404s if the id doesn't exist
    save_bill(order)
    return jsonify(order)


# ---------- reports (extra credit) ----------

def date_range():
    """?from=YYYY-MM-DD&to=YYYY-MM-DD, both inclusive, in local time; defaults to the last 30 days."""
    try:
        end = date.fromisoformat(request.args.get("to") or date.today().isoformat())
        start = date.fromisoformat(request.args.get("from") or (end - timedelta(days=29)).isoformat())
    except ValueError:
        raise BadRequest("dates must look like 2026-12-31")
    if start > end:
        raise BadRequest("'from' must not be after 'to'")
    return start, end, end + timedelta(days=1)  # exclusive upper bound covers the whole 'to' day


@app.get("/reports/sales")
@require("manager")
def sales_report():
    """All orders in a period plus totals."""
    start, end, before = date_range()
    orders = load_orders("WHERE created_at >= %s AND created_at < %s", (start, before))
    return jsonify(
        start=start.isoformat(), end=end.isoformat(), order_count=len(orders),
        revenue=round(sum(o["total"] for o in orders), 2),
        paid_revenue=round(sum(o["total"] for o in orders if o["status"] == "Paid"), 2),
        orders=orders,
    )


@app.get("/reports/bestsellers")
@require("manager")
def bestsellers():
    """Books ranked by copies sold in a period."""
    start, end, before = date_range()
    limit = request.args.get("limit", "10")
    if not limit.isdigit() or not 1 <= int(limit) <= 100:
        raise BadRequest("limit must be 1-100")
    with db() as conn, conn.cursor() as cur:
        cur.execute("""
            SELECT i.book_id, MAX(i.title) AS title, MAX(i.author) AS author,
                   SUM(i.qty) AS copies_sold, SUM(i.qty * i.price) AS revenue
            FROM order_items i JOIN orders o ON o.id = i.order_id
            WHERE o.created_at >= %s AND o.created_at < %s
            GROUP BY i.book_id ORDER BY copies_sold DESC, revenue DESC LIMIT %s""",
            (start, before, int(limit)))
        rows = cur.fetchall()
    return jsonify(start=start.isoformat(), end=end.isoformat(), books=[
        {**r, "copies_sold": int(r["copies_sold"]), "revenue": float(r["revenue"])} for r in rows
    ])


if __name__ == "__main__":
    app.run(host="127.0.0.1", port=int(os.environ.get("PORT", 8003)))
