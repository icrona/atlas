package main

import (
	"errors"
	"fmt"
	"time"

	"github.com/jackc/pgx/v5"
)

// The environment variables.
const (
	dbURLVar      = "INVARIANT_CHECKER_DB_URL"
	dbPasswordVar = "INVARIANT_CHECKER_DB_PASSWORD" // #nosec G101 -- the name of a variable, not a password
	stateFileVar  = "INVARIANT_CHECKER_STATE_FILE"
)

const connectTimeout = 10 * time.Second

type config struct {
	database  *pgx.ConnConfig
	stateFile string
}

func load(getenv func(string) string) (config, error) {
	url := getenv(dbURLVar)
	if url == "" {
		return config{}, fmt.Errorf("%s is required, for example postgres://ledger_checker@localhost:15432/ledger", dbURLVar)
	}
	database, err := pgx.ParseConfig(url)
	if err != nil {
		// The parser's message can repeat the value, which can hold a password.
		return config{}, errors.New(dbURLVar + " is not a PostgreSQL connection URL")
	}
	// Apart from the URL, so that a password needs no escaping.
	if password := getenv(dbPasswordVar); password != "" {
		database.Password = password
	}
	if database.ConnectTimeout == 0 {
		database.ConnectTimeout = connectTimeout
	}
	database.RuntimeParams["application_name"] = "invariant-checker"
	return config{database: database, stateFile: getenv(stateFileVar)}, nil
}
