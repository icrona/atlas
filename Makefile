# The entry point of the repository. Run "make help".
include versions.env

# The commit that change checks compare with.
BASE ?= $(shell git rev-parse --verify --quiet origin/main >/dev/null && echo origin/main || echo main)

.DEFAULT_GOAL := help
.PHONY: help up down test test-java test-go lint lint-docs lint-contracts lint-java lint-go breaking e2e generate \
	generate-java generate-go

help: ## List the targets
	@awk -F':.*## ' '/^[a-z0-9-]+:.*## / { printf "  make %-14s %s\n", $$1, $$2 }' Makefile

up: ## Start everything (not possible yet)
	@echo "Nothing can start yet. There is no service and no Compose file." >&2
	@exit 1

down: ## Stop everything
	@echo "Nothing to stop. There is no Compose file yet."

test: test-java test-go ## Run the unit and integration tests that exist
	@echo "Java and Go tests passed. There are no console tests yet."

test-java: ## Run the Java tests (needs JDK $(JDK_VERSION) and Docker)
	./gradlew test

test-go: generate-go ## Run the Go tests (needs Go $(GO_VERSION) and Docker)
	cd services/edge-api && go test -race ./...

lint: lint-docs lint-contracts lint-java lint-go ## Run the linters that exist

lint-java: ## Check Java formatting and architecture rules
	./gradlew spotlessCheck :ledger:test --tests 'dev.atlas.ledger.architecture.*'

lint-go: generate-go ## Check Go formatting, vet, lint and import boundaries (needs Docker)
	tools/lint-go.sh

lint-docs: ## Check links and anchors in Markdown files
	python3 tools/check_links.py

lint-contracts: ## Lint contracts/ and check for breaking changes (needs Docker)
	tools/contracts.sh lint
	tools/contracts.sh breaking "$(BASE)"

breaking: ## Only the breaking-change check, against BASE
	tools/contracts.sh breaking "$(BASE)"

e2e: ## Run the Playwright test (not possible yet)
	@echo "No end-to-end test ran. There is no stack and no test yet." >&2
	@exit 1

generate: generate-java generate-go ## Regenerate code from contracts/ (Java and Go)

generate-java:
	./gradlew generateProto

generate-go:
	tools/generate-go.sh
