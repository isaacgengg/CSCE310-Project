"""Book service: catalog search and book management, backed by MongoDB."""
import hmac
import os
import re
from datetime import datetime, timezone
from functools import wraps

import requests
from bson import ObjectId
from bson.errors import InvalidId
from flask import Flask, g, jsonify, request
from pymongo import MongoClient
from werkzeug.exceptions import BadRequest, HTTPException, NotFound

USER_SERVICE = os.environ.get("USER_SERVICE_URL", "http://127.0.0.1:8001")
INTERNAL_KEY = os.environ.get("INTERNAL_KEY", "dev-internal-key")
db = MongoClient(os.environ.get("MONGO_URL", "mongodb://127.0.0.1:27017"))["bookdb"]
app = Flask(__name__)

SEED_BOOKS = [
    ("Pride and Prejudice", "Jane Austen", 9.99, 12),
    ("Emma", "Jane Austen", 8.99, 7),
    ("1984", "George Orwell", 12.50, 15),
    ("Animal Farm", "George Orwell", 7.99, 20),
    ("To Kill a Mockingbird", "Harper Lee", 11.25, 10),
    ("The Great Gatsby", "F. Scott Fitzgerald", 10.00, 9),
    ("Moby-Dick", "Herman Melville", 13.75, 5),
    ("Frankenstein", "Mary Shelley", 8.50, 11),
    ("Dracula", "Bram Stoker", 9.25, 8),
    ("The Hobbit", "J.R.R. Tolkien", 14.99, 14),
    ("The Fellowship of the Ring", "J.R.R. Tolkien", 16.99, 6),
    ("Brave New World", "Aldous Huxley", 11.99, 10),
    ("Fahrenheit 451", "Ray Bradbury", 10.49, 13),
    ("The Catcher in the Rye", "J.D. Salinger", 9.75, 7),
    ("Jane Eyre", "Charlotte Bronte", 8.75, 9),
    ("Wuthering Heights", "Emily Bronte", 8.25, 6),
    ("Crime and Punishment", "Fyodor Dostoevsky", 15.50, 4),
    ("The Odyssey", "Homer", 12.00, 8),
    ("Introduction to Algorithms", "Thomas H. Cormen", 89.99, 3),
    ("Database System Concepts", "Abraham Silberschatz", 79.50, 5),
]


def setup():
    db.reviews.create_index([("book_id", 1), ("user_id", 1)], unique=True)
    if db.books.estimated_document_count() == 0:
        db.books.insert_many(
            {"title": t, "author": a, "price": p, "copies": c} for t, a, p, c in SEED_BOOKS
        )


# ---------- helpers ----------

@app.errorhandler(HTTPException)
def http_error(e):
    return jsonify(error=e.description), e.code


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


def oid(book_id):
    try:
        return ObjectId(book_id)
    except (InvalidId, TypeError):
        raise NotFound("book not found")


def ratings_for(ids):
    """Average rating and review count per book id, in one query."""
    rows = db.reviews.aggregate([
        {"$match": {"book_id": {"$in": ids}}},
        {"$group": {"_id": "$book_id", "avg": {"$avg": "$rating"}, "count": {"$sum": 1}}},
    ])
    return {r["_id"]: r for r in rows}


def book_json(b, ratings):
    r = ratings.get(b["_id"])
    return {"id": str(b["_id"]), "title": b["title"], "author": b["author"],
            "price": b["price"], "copies": b["copies"],
            "rating": round(r["avg"], 1) if r else None, "review_count": r["count"] if r else 0}


# ---------- endpoints ----------

@app.get("/books")
@require("customer", "manager")
def search():
    """FR4: keyword matched case-insensitively against title and author. Empty keyword lists everything."""
    q = request.args.get("q", "").strip()
    query = {}
    if q:
        pattern = {"$regex": re.escape(q), "$options": "i"}
        query = {"$or": [{"title": pattern}, {"author": pattern}]}
    # ponytail: regex scan is fine for a classroom catalog; add a text index if it grows to 100k+ books.
    books = list(db.books.find(query).sort("title", 1).limit(500))
    ratings = ratings_for([b["_id"] for b in books])
    return jsonify([book_json(b, ratings) for b in books])


@app.get("/books/<book_id>")
@require("customer", "manager")
def get_book(book_id):
    b = db.books.find_one({"_id": oid(book_id)})
    if not b:
        raise NotFound("book not found")
    out = book_json(b, ratings_for([b["_id"]]))
    out["reviews"] = [
        {"username": r["username"], "rating": r["rating"], "comment": r["comment"],
         "created_at": r["created_at"].isoformat()}
        for r in db.reviews.find({"book_id": b["_id"]}).sort("created_at", -1)
    ]
    return jsonify(out)


BOOK_FIELDS = {"title": str, "author": str, "price": (int, float), "copies": int}


def parse_book(data, partial):
    """Validates a manager's book payload. partial=True (updates) allows a subset of fields."""
    out = {}
    for key, kind in BOOK_FIELDS.items():
        if key not in data:
            if partial:
                continue
            raise BadRequest(f"{key} is required")
        value = data[key]
        if isinstance(value, bool) or not isinstance(value, kind):
            raise BadRequest(f"{key} has the wrong type")
        if kind is str:
            value = value.strip()
            if not value or len(value) > 255:
                raise BadRequest(f"{key} must be 1-255 characters")
        elif value < 0:
            raise BadRequest(f"{key} cannot be negative")
        out[key] = round(float(value), 2) if key == "price" else value
    if not out:
        raise BadRequest("nothing to update")
    return out


@app.post("/books")
@require("manager")
def add_book():
    """FR14: add a new title."""
    book = parse_book(body(), partial=False)
    book["_id"] = db.books.insert_one(book).inserted_id
    return jsonify(book_json(book, {})), 201


@app.put("/books/<book_id>")
@require("manager")
def update_book(book_id):
    """FR14: update any of title, author, price, copies."""
    changes = parse_book(body(), partial=True)
    b = db.books.find_one_and_update({"_id": oid(book_id)}, {"$set": changes}, return_document=True)
    if not b:
        raise NotFound("book not found")
    return jsonify(book_json(b, ratings_for([b["_id"]])))


@app.post("/books/<book_id>/reviews")
@require("customer")
def add_review(book_id):
    """Extra credit: a customer rates a book 1-5 with an optional comment. Re-reviewing replaces the old one."""
    data = body()
    rating, comment = data.get("rating"), data.get("comment", "")
    if isinstance(rating, bool) or not isinstance(rating, int) or not 1 <= rating <= 5:
        raise BadRequest("rating must be a whole number from 1 to 5")
    if not isinstance(comment, str) or len(comment) > 1000:
        raise BadRequest("comment must be text up to 1000 characters")
    _id = oid(book_id)
    if not db.books.count_documents({"_id": _id}, limit=1):
        raise NotFound("book not found")
    review = {"book_id": _id, "user_id": g.user["user_id"], "username": g.user["username"],
              "rating": rating, "comment": comment.strip(), "created_at": datetime.now(timezone.utc)}
    db.reviews.replace_one({"book_id": _id, "user_id": g.user["user_id"]}, review, upsert=True)
    return jsonify(rating=rating, comment=review["comment"]), 201


# ---------- internal: called only by the order service ----------

def internal(fn):
    """Service-to-service endpoints, protected by a shared key instead of a user token."""
    @wraps(fn)
    def wrapper(*args, **kwargs):
        if not hmac.compare_digest(request.headers.get("X-Internal-Key", ""), INTERNAL_KEY):
            return jsonify(error="forbidden"), 403
        return fn(*args, **kwargs)
    return wrapper


def parse_items(data):
    items = data.get("items")
    if not isinstance(items, list) or not items:
        raise BadRequest("items must be a non-empty list")
    out = []
    for it in items:
        qty = it.get("qty") if isinstance(it, dict) else None
        if isinstance(qty, bool) or not isinstance(qty, int) or qty < 1:
            raise BadRequest("each item needs a book_id and a positive whole qty")
        out.append((oid(it.get("book_id")), qty))
    return out


def restock(reserved):
    for _id, qty in reserved:
        db.books.update_one({"_id": _id}, {"$inc": {"copies": qty}})


@app.post("/internal/reserve")
@internal
def reserve():
    """Takes copies out of stock and returns the authoritative title/author/price for each item.
    All or nothing: if any book is short, everything already taken is put back."""
    reserved, out = [], []
    for _id, qty in parse_items(body()):
        # Atomic check-and-decrement, so two simultaneous orders can't oversell.
        b = db.books.find_one_and_update({"_id": _id, "copies": {"$gte": qty}}, {"$inc": {"copies": -qty}})
        if not b:
            restock(reserved)
            existing = db.books.find_one({"_id": _id})
            if not existing:
                raise NotFound("book not found")
            return jsonify(error=f"only {existing['copies']} copies of '{existing['title']}' left"), 409
        reserved.append((_id, qty))
        out.append({"book_id": str(_id), "title": b["title"], "author": b["author"], "price": b["price"], "qty": qty})
    return jsonify(items=out)


@app.post("/internal/release")
@internal
def release():
    """Puts copies back, for when the order service fails after reserving."""
    restock(parse_items(body()))
    return jsonify(ok=True)


if __name__ == "__main__":
    setup()
    app.run(host="127.0.0.1", port=int(os.environ.get("PORT", 8002)))
