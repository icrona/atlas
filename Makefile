# The entry point of the repository. Run "make help".
include versions.env

# The commit that change checks compare with.
BASE ?= $(shell git rev-parse --verify --quiet origin/main >/dev/null && echo origin/main || echo main)

.DEFAULT_GOAL := help
.PHONY: help up up-core cloud-up spike down logs ps smoke trace-check test test-java test-go test-web lint lint-docs lint-contracts lint-java mutation lint-go lint-web lint-e2e lint-terraform \
	lint-ci lint-env pins breaking invariants load bench e2e generate generate-java generate-go generate-web

help: ## List the targets
	@awk -F':.*## ' '/^[a-z0-9-]+:.*## / { printf "  make %-14s %s\n", $$1, $$2 }' Makefile

up: ## Build and start the stack with console and telemetry; with a LocalStack token, the cloud part too
	tools/up.sh

up-core: ## The same without the console and the telemetry stack
	tools/up.sh core

cloud-up: ## Start LocalStack and apply Terraform to it (needs LOCALSTACK_AUTH_TOKEN)
	tools/cloud.sh up

spike: ## Check the cloud resources through real API calls (after "make cloud-up"); restarts LocalStack
	tools/spike-localstack.sh

down: ## Stop the stack and remove its containers and volumes
	tools/compose.sh --profile '*' down --volumes --remove-orphans

ps: ## Show the containers of the stack
	tools/compose.sh --profile '*' ps --all

logs: ## Show the last log lines (ARGS=--follow to keep reading)
	tools/compose.sh --profile '*' logs --tail 200 $(ARGS)

smoke: ## Check the running stack; stops and restarts the ledger and PostgreSQL
	tools/smoke.sh

trace-check: ## Check that one request is one trace across both services and the database (after "make up")
	tools/trace-check.sh

invariants: ## Recompute the ledger's invariants on the running stack; fails on a violation (ARGS=--json)
	tools/compose.sh --profile tools run --rm --no-deps --build invariant-checker $(ARGS)

# The image is built apart from the run, so that nothing of the build lands in the report.
loadgen = tools/compose.sh --profile tools run --rm --no-deps -T loadgen

load: ## Post entries to the running stack's ledger and measure them (ARGS="--clients 8 --duration 30s")
	tools/compose.sh --profile tools build loadgen
	$(loadgen) $(ARGS)

bench: ## The ledger benchmark at 1, 8 and 32 clients, then the invariants; JSON in tmp/ (needs a running stack)
	tools/compose.sh --profile tools build loadgen
	mkdir -p tmp
	out=tmp/bench-$$(date -u +%Y%m%dT%H%M%SZ).json; $(loadgen) bench --json $(ARGS) > $$out; \
		status=$$?; echo "Report: $$out"; $(MAKE) invariants ARGS= && exit $$status

# Says what is missing, instead of "command not found".
need-npm = @command -v npm >/dev/null || { echo "This needs Node $(NODE_VERSION) and npm. See README.md, Prerequisites." >&2; exit 1; }
need-go = @command -v go >/dev/null || { echo "This needs Go $(GO_VERSION). See README.md, Prerequisites." >&2; exit 1; }

test: test-java test-go test-web ## Run the unit and integration tests

test-java: ## Run the Java tests (needs JDK $(JDK_VERSION) and Docker)
	./gradlew test

# The old report goes first, so that the summary is never of an earlier run. --rerun: a run is never taken from a cache.
pit_reports = services/ledger/build/reports/pitest services/payments/build/reports/pitest libs/java/build/reports/pitest

mutation: ## Mutation test the domains and the token rules (needs JDK $(JDK_VERSION)); fails under 85 %
	rm -rf $(pit_reports)
	./gradlew --continue :ledger:pitest --rerun :payments:pitest --rerun :libs-java:pitest --rerun; status=$$?; \
		for report in $(pit_reports); do python3 tools/mutation_summary.py $$report/mutations.xml || status=1; done; \
		exit $$status

test-go: generate-go ## Run the Go tests (needs Go $(GO_VERSION) and Docker)
	cd libs/go && go test -race ./...
	# -count=1: its tests read files of the repository outside the module, which the test cache does not watch.
	cd services/edge-api && go test -race -count=1 ./...
	# -count=1: its tests read the ledger's migrations, outside the module, which the test cache does not watch.
	cd ops/invariant-checker && go test -race -count=1 ./...
	# -count=1: a test reads infra/compose/dev.env, outside the module.
	cd ops/loadgen && go test -race -count=1 ./...
	# -count=1: a test reads infra/compose/dev.env, outside the module.
	cd sim/bank-sim && go test -race -count=1 ./...

lint: lint-docs lint-env lint-ci lint-contracts lint-java lint-go lint-web lint-e2e lint-terraform ## Run all linters

lint-java: ## Check Java formatting and architecture rules
	./gradlew spotlessCheck :libs-java:test --tests 'dev.atlas.libs.architecture.*' \
		:ledger:test --tests 'dev.atlas.ledger.architecture.*' \
		:payments:test --tests 'dev.atlas.payments.architecture.*'

lint-go: generate-go ## Check Go formatting, vet, lint and import boundaries (needs Docker)
	tools/lint-go.sh

test-web: web/node_modules/.package-lock.json ## Run the console tests (needs Node $(NODE_VERSION))
	cd web && npm test

lint-web: web/node_modules/.package-lock.json ## ESLint, formatting and types of the console
	cd web && npm run lint

lint-e2e: e2e/node_modules/.package-lock.json ## ESLint, formatting and types of the end-to-end tests
	cd e2e && npm run lint

lint-ci: ## actionlint on the workflows and shellcheck on the shell scripts (needs Docker)
	tools/lint-ci.sh

lint-env: ## Check that .env.example lists the variables that are read, and that no host port is used twice
	python3 tools/check_env_example.py

pins: ## List every pinned image, to review by hand
	tools/check-pins.sh

# npm writes this file on every install, so packages are installed again only when the package files change.
web/node_modules/.package-lock.json: web/package.json web/package-lock.json
	$(need-npm)
	cd web && npm ci --no-fund

e2e/node_modules/.package-lock.json: e2e/package.json e2e/package-lock.json
	$(need-npm)
	cd e2e && npm ci --no-fund

lint-terraform: ## Format, validate and policy scan of infra/terraform (needs Docker)
	tools/lint-terraform.sh

lint-docs: ## Check links and anchors in Markdown files
	python3 tools/check_links.py

lint-contracts: ## Lint contracts/ and check for breaking changes (needs Docker)
	tools/contracts.sh lint
	tools/contracts.sh breaking "$(BASE)"

breaking: ## Only the breaking-change check, against BASE
	tools/contracts.sh breaking "$(BASE)"

e2e: e2e/node_modules/.package-lock.json ## Run the Playwright test against the running stack (after "make up")
	cd e2e && npm test

generate: generate-java generate-go generate-web ## Regenerate code from contracts/

generate-java:
	./gradlew generateProto

generate-go:
	$(need-go)
	tools/generate-go.sh
	ops/loadgen/generate.sh

generate-web: web/node_modules/.package-lock.json
	cd web && npm run generate
