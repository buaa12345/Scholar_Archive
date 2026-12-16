CREATE TABLE IF NOT EXISTS asap_document (
  bucket VARCHAR(40) NOT NULL,
  id VARCHAR(180) NOT NULL,
  payload JSON NOT NULL,
  PRIMARY KEY (bucket, id)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS asap_transaction_lock (id INT NOT NULL PRIMARY KEY) ENGINE=InnoDB;
INSERT IGNORE INTO asap_transaction_lock(id) VALUES (1);
