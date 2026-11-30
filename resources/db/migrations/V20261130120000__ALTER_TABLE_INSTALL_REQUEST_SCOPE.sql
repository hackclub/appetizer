ALTER TABLE install_request_scope ADD optional_review BOOLEAN DEFAULT FALSE NOT NULL;
ALTER TABLE install_request_scope ADD excluded BOOLEAN DEFAULT FALSE NOT NULL;
COMMENT ON COLUMN install_request_scope.optional_review IS 'If the scope is optional and (together with the other optional_review scopes) the only reason the request needs a review';
COMMENT ON COLUMN install_request_scope.excluded IS 'If the (optional) scope was left out when the request was approved, so it was not granted';
