-- Runs once, on first start of the MySQL container.
-- Each service owns its own database.

CREATE DATABASE IF NOT EXISTS userdb;
CREATE DATABASE IF NOT EXISTS orderdb;
GRANT ALL PRIVILEGES ON userdb.* TO 'bookstore'@'%';
GRANT ALL PRIVILEGES ON orderdb.* TO 'bookstore'@'%';

USE userdb;

CREATE TABLE users (
  id            INT AUTO_INCREMENT PRIMARY KEY,
  username      VARCHAR(50)  NOT NULL UNIQUE,
  password_hash VARCHAR(255) NOT NULL,
  email         VARCHAR(255) NOT NULL,
  role          ENUM('customer', 'manager') NOT NULL DEFAULT 'customer',
  created_at    TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- One row per logged-in session; deleted on logout.
CREATE TABLE sessions (
  token      CHAR(64) PRIMARY KEY,
  user_id    INT NOT NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
);

USE orderdb;

-- user_id points at userdb.users; no cross-database FK so the services stay independent.
CREATE TABLE orders (
  id         INT AUTO_INCREMENT PRIMARY KEY,
  user_id    INT NOT NULL,
  username   VARCHAR(50) NOT NULL,
  email      VARCHAR(255) NOT NULL,
  total      DECIMAL(10, 2) NOT NULL,
  status     ENUM('Pending', 'Paid') NOT NULL DEFAULT 'Pending',
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  INDEX (user_id),
  INDEX (created_at)
);

-- Title and price are copied at purchase time so the bill never changes.
CREATE TABLE order_items (
  id       INT AUTO_INCREMENT PRIMARY KEY,
  order_id INT NOT NULL,
  book_id  CHAR(24) NOT NULL,
  title    VARCHAR(255) NOT NULL,
  author   VARCHAR(255) NOT NULL,
  price    DECIMAL(10, 2) NOT NULL,
  qty      INT NOT NULL,
  FOREIGN KEY (order_id) REFERENCES orders(id) ON DELETE CASCADE
);
