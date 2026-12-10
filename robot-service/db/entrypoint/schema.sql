-- Accounts (app slice 1) first: robot.owner_id references user.
-- Existing databases get new tables from db.create_all() and new robot
-- columns from the startup migration; this file covers fresh ones.
CREATE TABLE `user` (
  `id` varbinary(16) NOT NULL,
  `username` varchar(32) NOT NULL,
  `password_hash` varchar(255) DEFAULT NULL,
  `github_id` bigint DEFAULT NULL,
  `github_login` varchar(64) DEFAULT NULL,
  `role` varchar(16) NOT NULL,
  `is_active` tinyint(1) NOT NULL,
  `token_version` int NOT NULL DEFAULT 0,
  `created_at` datetime NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_username` (`username`),
  UNIQUE KEY `uq_github_id` (`github_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `invite_code` (
  `id` varbinary(16) NOT NULL,
  `code_hash` varchar(64) NOT NULL,
  `created_by` varbinary(16) NOT NULL,
  `used_by` varbinary(16) DEFAULT NULL,
  `created_at` datetime NOT NULL,
  `expires_at` datetime DEFAULT NULL,
  `used_at` datetime DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_code_hash` (`code_hash`),
  CONSTRAINT `fk_invite_created_by` FOREIGN KEY (`created_by`) REFERENCES `user` (`id`),
  CONSTRAINT `fk_invite_used_by` FOREIGN KEY (`used_by`) REFERENCES `user` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `api_key` (
  `id` varbinary(16) NOT NULL,
  `user_id` varbinary(16) NOT NULL,
  `name` varchar(64) NOT NULL,
  `key_prefix` varchar(16) NOT NULL,
  `key_hash` varchar(64) NOT NULL,
  `scopes` varchar(255) DEFAULT NULL,
  `expires_at` datetime DEFAULT NULL,
  `created_at` datetime NOT NULL,
  `last_used_at` datetime DEFAULT NULL,
  `revoked_at` datetime DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_key_hash` (`key_hash`),
  CONSTRAINT `fk_api_key_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Robots + versions (app slice 2). Names unique per owner among live
-- robots (enforced in the service), not globally.
CREATE TABLE `robot` (
  `id` varbinary(16) NOT NULL,
  `name` varchar(64) NOT NULL,
  `file_name` varchar(128) NOT NULL,
  `owner_id` varbinary(16) DEFAULT NULL,
  `author_name` varchar(128) DEFAULT NULL,
  `author_markdown` text DEFAULT NULL,
  `ai_built` tinyint(1) NOT NULL DEFAULT 0,
  `ladder_participation` tinyint(1) NOT NULL DEFAULT 1,
  `private_ladder_allowed` tinyint(1) NOT NULL DEFAULT 1,
  `created_at` datetime NOT NULL,
  `deleted_at` datetime DEFAULT NULL,
  PRIMARY KEY (`id`),
  CONSTRAINT `fk_robot_owner` FOREIGN KEY (`owner_id`) REFERENCES `user` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `robot_version` (
  `id` varbinary(16) NOT NULL,
  `robot_id` varbinary(16) NOT NULL,
  `version_label` varchar(64) DEFAULT NULL,
  `classname` varchar(255) DEFAULT NULL,
  `file_name` varchar(128) NOT NULL,
  `jar_sha256` varchar(64) DEFAULT NULL,
  `language` varchar(32) NOT NULL DEFAULT 'java',
  `runtime` varchar(32) NOT NULL DEFAULT 'jvm',
  `protocol_version` varchar(16) DEFAULT NULL,
  `upload_actor_id` varbinary(16) DEFAULT NULL,
  `upload_idempotency_key` varchar(128) DEFAULT NULL,
  `upload_fingerprint` varchar(64) DEFAULT NULL,
  `is_active` tinyint(1) NOT NULL DEFAULT 0,
  `created_at` datetime NOT NULL,
  PRIMARY KEY (`id`),
  KEY `ix_robot_version_robot_id` (`robot_id`),
  UNIQUE KEY `uq_robot_version_upload_idempotency`
    (`upload_actor_id`, `upload_idempotency_key`),
  CONSTRAINT `fk_robot_version_robot` FOREIGN KEY (`robot_id`) REFERENCES `robot` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `password_reset_token` (
  `id` varbinary(16) NOT NULL,
  `user_id` varbinary(16) NOT NULL,
  `token_hash` varchar(64) NOT NULL,
  `created_by` varbinary(16) NOT NULL,
  `created_at` datetime NOT NULL,
  `expires_at` datetime NOT NULL,
  `used_at` datetime DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_reset_token_hash` (`token_hash`),
  CONSTRAINT `fk_reset_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`),
  CONSTRAINT `fk_reset_created_by` FOREIGN KEY (`created_by`) REFERENCES `user` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
