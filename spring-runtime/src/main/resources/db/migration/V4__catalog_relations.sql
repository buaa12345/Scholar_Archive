-- Catalog relations are rebuilt from the last committed DTO during the v4 upgrade.
INSERT IGNORE INTO asap_transaction_lock(id) VALUES (2),(3),(4);
CREATE TABLE IF NOT EXISTS asap_work (
  work_id VARCHAR(180) PRIMARY KEY,
  kind VARCHAR(24) NOT NULL,
  work_year INT NOT NULL,
  visible BOOLEAN NOT NULL,
  simulated BOOLEAN NOT NULL,
  citations BIGINT NOT NULL,
  source_name VARCHAR(255) NOT NULL,
  dedup_key CHAR(64),
  title_key CHAR(64) NOT NULL,
  quality_key CHAR(64) NOT NULL,
  KEY ix_summary (visible, simulated, kind, work_year, citations),
  KEY ix_year (visible, work_year, kind),
  KEY ix_source (source_name, visible),
  KEY ix_dedup (dedup_key),
  KEY ix_title (title_key),
  KEY ix_quality (visible, quality_key)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS asap_work_author (
  work_id VARCHAR(180) NOT NULL, position_no INT NOT NULL, scholar_id VARCHAR(180),
  display_name VARCHAR(512) NOT NULL, contributor_role VARCHAR(40) NOT NULL, corresponding_author BOOLEAN NOT NULL,
  PRIMARY KEY(work_id,position_no), KEY ix_contributor (scholar_id,work_id),
  FOREIGN KEY (work_id) REFERENCES asap_work(work_id) ON DELETE CASCADE
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS asap_scholar (
  scholar_id VARCHAR(180) PRIMARY KEY, visible BOOLEAN NOT NULL, display_name VARCHAR(512) NOT NULL,
  normalized_name VARCHAR(512) NOT NULL, short_name VARCHAR(512) NOT NULL,
  profile_text TEXT NOT NULL, orcid CHAR(19) NOT NULL, public_orcid CHAR(16) NOT NULL,
  KEY ix_directory (visible,display_name,scholar_id),
  KEY ix_full_name (normalized_name,visible), KEY ix_short_name (short_name,visible),
  KEY ix_orcid (orcid), KEY ix_directory_orcid (public_orcid,visible)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS asap_reference (
  category VARCHAR(20) NOT NULL, ref_id VARCHAR(180) NOT NULL, search_text TEXT NOT NULL,
  PRIMARY KEY(category,ref_id)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS asap_work_field (
  work_id VARCHAR(180) NOT NULL, field_id VARCHAR(180) NOT NULL,
  PRIMARY KEY(work_id,field_id), KEY ix_work_field (field_id,work_id),
  FOREIGN KEY (work_id) REFERENCES asap_work(work_id) ON DELETE CASCADE
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS asap_work_institution (
  work_id VARCHAR(180) NOT NULL, institution_id VARCHAR(180) NOT NULL,
  PRIMARY KEY(work_id,institution_id), KEY ix_work_institution (institution_id,work_id),
  FOREIGN KEY (work_id) REFERENCES asap_work(work_id) ON DELETE CASCADE
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS asap_scholar_field (
  scholar_id VARCHAR(180) NOT NULL, field_id VARCHAR(180) NOT NULL,
  PRIMARY KEY(scholar_id,field_id), KEY ix_scholar_field (field_id,scholar_id),
  FOREIGN KEY (scholar_id) REFERENCES asap_scholar(scholar_id) ON DELETE CASCADE
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS asap_scholar_institution (
  scholar_id VARCHAR(180) NOT NULL, institution_id VARCHAR(180) NOT NULL,
  PRIMARY KEY(scholar_id,institution_id), KEY ix_scholar_institution (institution_id,scholar_id),
  FOREIGN KEY (scholar_id) REFERENCES asap_scholar(scholar_id) ON DELETE CASCADE
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS asap_portal (
  portal_id VARCHAR(180) PRIMARY KEY, scholar_id VARCHAR(180) NOT NULL, KEY ix_portal (scholar_id)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS asap_index_due (
  event_id VARCHAR(180) PRIMARY KEY, due_at BIGINT NOT NULL, KEY ix_due (due_at,event_id)
) ENGINE=InnoDB;
