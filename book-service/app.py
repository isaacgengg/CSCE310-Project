"""Book service: catalog search and book management, backed by MongoDB."""
import os
import re
from functools import wraps

import requests
from bson import ObjectId
from bson.errors import InvalidId
from flask import Flask, g, jsonify, request
from pymongo import MongoClient
from werkzeug.exceptions import BadRequest, HTTPException, NotFound

USER_SERVICE = os.environ.get("USER_SERVICE_URL", "http://127.0.0.1:8001")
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


def seed():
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


def book_json(b):
    return {"id": str(b["_id"]), "title": b["title"], "author": b["author"],
            "price": b["price"], "copies": b["copies"]}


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
    return jsonify([book_json(b) for b in db.books.find(query).sort("title", 1).limit(500)])


@app.get("/books/<book_id>")
@require("customer", "manager")
def get_book(book_id):
    b = db.books.find_one({"_id": oid(book_id)})
    if not b:
        raise NotFound("book not found")
    return jsonify(book_json(b))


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
    return jsonify(book_json(book)), 201


@app.put("/books/<book_id>")
@require("manager")
def update_book(book_id):
    """FR14: update any of title, author, price, copies."""
    changes = parse_book(body(), partial=True)
    b = db.books.find_one_and_update({"_id": oid(book_id)}, {"$set": changes}, return_document=True)
    if not b:
        raise NotFound("book not found")
    return jsonify(book_json(b))


if __name__ == "__main__":
    seed()
    app.run(host="127.0.0.1", port=int(os.environ.get("PORT", 8002)))
