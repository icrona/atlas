# The entry point of the repository. Run "make help".
include versions.env

# The commit that change checks compare with.
BASE ?= $(shell git rev-parse --verify --quiet origin/main >/dev/null && echo origin/main || echo main)

.DEFAULT_GOAL := help
.PHONY: help up down test lint lint-docs lint-contracts breaking e2e generate

help: ## List the targets
	@awk -F':.*## ' '/^[a-z0-9-]+:.*## / { printf "  make %-14s %s\n", $$1, $$2 }' Makefile

up: ## Start everything (not possible yet)
	@echo "Nothing can start yet. There is no service and no Compose file." >&2
	@exit 1

down: ## Stop everything
	@echo "Nothing to stop. There is no Compose file yet."

test: ## Run unit and integration tests (none yet)
	@echo "No tests ran. There is no Java, Go or console code yet." >&2
	@exit 1

lint: lint-docs lint-contracts ## Run the linters that exist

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

generate: ## Regenerate code from contracts/ (not possible yet)
	@echo "Nothing was generated. The generators arrive with the code that uses them. See contracts/README.md." >&2
	@exit 1
