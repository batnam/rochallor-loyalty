-- Bind the business zone on the first profile boot after the upgrade.
ALTER TABLE deployment_identity ADD COLUMN business_zone VARCHAR(128);
