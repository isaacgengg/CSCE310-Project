"""End-to-end smoke test against the running services. Run: .venv/bin/python test_flow.py"""
import os
import secrets

import requests

USERS, BOOKS, ORDERS = "http://127.0.0.1:8001", "http://127.0.0.1:8002", "http://127.0.0.1:8003"


def auth(token):
    return {"Authorization": f"Bearer {token}"}


def login(username, password):
    r = requests.post(f"{USERS}/login", json={"username": username, "password": password})
    assert r.status_code == 200, r.text
    return r.json()["token"]


# FR3: sign up a fresh customer
name = "test_" + secrets.token_hex(4)
r = requests.post(f"{USERS}/register", json={"username": name, "password": "password123", "email": f"{name}@example.com"})
assert r.status_code == 200, r.text
assert requests.post(f"{USERS}/register", json={"username": name, "password": "password123", "email": "a@b.co"}).status_code == 409

# FR1: login; bad password rejected
assert requests.post(f"{USERS}/login", json={"username": name, "password": "wrong"}).status_code == 401
cust = login(name, "password123")
mgr = login(os.environ.get("MANAGER_USERNAME", "manager"), os.environ.get("MANAGER_PASSWORD", "manager123"))

# N4: no token, no search
assert requests.get(f"{BOOKS}/books?q=orwell").status_code == 401

# FR4/FR5: keyword hits both author and title
by_author = requests.get(f"{BOOKS}/books?q=ORWELL", headers=auth(cust)).json()
assert {b["title"] for b in by_author} >= {"1984", "Animal Farm"}, by_author
by_title = requests.get(f"{BOOKS}/books?q=hobbit", headers=auth(cust)).json()
assert by_title and all({"title", "author", "price"} <= b.keys() for b in by_title)

# FR14: manager adds a book; customer can't
new_book = {"title": f"Test Book {name}", "author": "Smoke Test", "price": 10.5, "copies": 3}
assert requests.post(f"{BOOKS}/books", json=new_book, headers=auth(cust)).status_code == 403
book = requests.post(f"{BOOKS}/books", json=new_book, headers=auth(mgr)).json()
hobbit = by_title[0]

# FR6-FR8: order two books in one transaction; server-side prices
r = requests.post(f"{ORDERS}/orders", headers=auth(cust),
                  json={"items": [{"book_id": book["id"], "qty": 2}, {"book_id": hobbit["id"], "qty": 1}]})
assert r.status_code == 201, r.text
order = r.json()
assert order["total"] == round(2 * 10.5 + hobbit["price"], 2) and order["status"] == "Pending"
assert len(order["items"]) == 2

# Stock went down, and overselling is refused without touching stock
assert requests.get(f"{BOOKS}/books/{book['id']}", headers=auth(cust)).json()["copies"] == 1
r = requests.post(f"{ORDERS}/orders", headers=auth(cust), json={"items": [{"book_id": book["id"], "qty": 5}]})
assert r.status_code == 409, r.text
assert requests.get(f"{BOOKS}/books/{book['id']}", headers=auth(cust)).json()["copies"] == 1

# FR9: bill saved as HTML (only checkable when the service runs on this machine)
if os.path.exists(order["bill_file"]):
    assert f"Bill for order #{order['id']}" in open(order["bill_file"]).read()

# N5: managers can't order, customers can't see all orders or change status
assert requests.post(f"{ORDERS}/orders", headers=auth(mgr), json={"items": [{"book_id": book["id"], "qty": 1}]}).status_code == 403
assert requests.get(f"{ORDERS}/orders", headers=auth(cust)).status_code == 403
assert requests.put(f"{ORDERS}/orders/{order['id']}/status", headers=auth(cust), json={"status": "Paid"}).status_code == 403

# Order history only shows the caller's orders
mine = requests.get(f"{ORDERS}/orders/mine", headers=auth(cust)).json()
assert [o["id"] for o in mine] == [order["id"]]

# FR12/FR13: manager sees it and marks it paid
assert order["id"] in [o["id"] for o in requests.get(f"{ORDERS}/orders", headers=auth(mgr)).json()]
r = requests.put(f"{ORDERS}/orders/{order['id']}/status", headers=auth(mgr), json={"status": "Paid"})
assert r.json()["status"] == "Paid"

# Reviews
assert requests.post(f"{BOOKS}/books/{book['id']}/reviews", headers=auth(cust), json={"rating": 4, "comment": "nice"}).status_code == 201
assert requests.get(f"{BOOKS}/books/{book['id']}", headers=auth(cust)).json()["rating"] == 4.0

# Reports include the new order
report = requests.get(f"{ORDERS}/reports/sales", headers=auth(mgr)).json()
assert order["id"] in [o["id"] for o in report["orders"]]
best = requests.get(f"{ORDERS}/reports/bestsellers?limit=100", headers=auth(mgr)).json()["books"]
assert book["id"] in [b["book_id"] for b in best]

# FR2: logout kills the token everywhere
assert requests.post(f"{USERS}/logout", headers=auth(cust)).status_code == 200
assert requests.get(f"{BOOKS}/books", headers=auth(cust)).status_code == 401

print("All checks passed")
