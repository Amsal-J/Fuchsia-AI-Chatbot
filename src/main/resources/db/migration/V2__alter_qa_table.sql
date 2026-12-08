-- product_id dropped: most questions aren't tied to a specific product
ALTER TABLE qa_entries DROP COLUMN product_id;