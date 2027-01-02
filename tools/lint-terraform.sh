#!/usr/bin/env bash
# "make lint-terraform": format, validate and the policy scan of infra/terraform. Needs Docker, and no token.
set -euo pipefail

cd "$(dirname "$0")/.."

trivy=$(grep '^TRIVY_IMAGE=' versions.env | cut -d= -f2-)

# The image holds the code as it is now, and the provider.
tools/compose.sh --profile cloud build terraform-apply

echo "terraform fmt -check"
docker run --rm --network none atlas/terraform fmt
echo "terraform validate"
docker run --rm --network none atlas/terraform validate

# The checks are the ones built into the pinned scanner: the same result on every run. It logs an ERROR about an
# empty check cache before it falls back to them. That line is expected.
scan() {
  docker run --rm --network none --volume "$PWD/infra/terraform:/src:ro" "$trivy" config \
    --skip-check-update --skip-version-check --misconfig-scanners terraform --skip-dirs .terraform \
    --exit-code 1 "$@" /src
}
echo "Policy scan, LocalStack"
scan
echo "Policy scan, real account"
scan --tf-vars /src/scan-aws.tfvars
