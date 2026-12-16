-- No users, example records, or public API harvesting in a new deployment.
INSERT IGNORE INTO asap_document(bucket, id, payload) VALUES (
    'sources', 'DS-TEMPLATE', JSON_OBJECT(
        'sourceId', 'DS-TEMPLATE',
        'name', 'Authorized JSON template',
        'accessMode', 'MANUAL_TEMPLATE',
        'supportedTypes', JSON_ARRAY('PAPER', 'PATENT', 'PROJECT', 'AWARD'),
        'enabled', CAST('true' AS JSON),
        'whitelistStatus', 'APPROVED',
        'licenseSummary', 'Administrators may upload only public or expressly authorized metadata.',
        'adapter', 'template'
    )
);
