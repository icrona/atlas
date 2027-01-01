#!/usr/bin/env bash
# "check && pass || fail" is the shape of every check below. pass only prints, so it cannot fail and reach fail.
# shellcheck disable=SC2015
# "make spike": checks the applied cloud resources through real API calls (docs/spikes/0002). Run "make cloud-up"
# first. It removes and recreates the LocalStack container on the way, so everything in LocalStack is lost.
set -euo pipefail

cd "$(dirname "$0")/.."

compose() { tools/compose.sh --profile cloud "$@"; }

region=ap-southeast-1
key_id=00000000-0000-4000-8000-000000000001
bucket=atlas-statements
queue=atlas-statements
dead_letter=atlas-statements-dead-letter
secret=atlas/bank/statement-signing-secret
table=atlas-spike
# How long to wait for DynamoDB to remove an expired item by itself.
ttl_wait=${ATLAS_SPIKE_TTL_WAIT:-90}

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

failed=0
pass() { echo "PASS: $1"; }
fail() {
  echo "FAIL: $1" >&2
  failed=1
}
die() {
  echo "FAIL: $1" >&2
  exit 1
}

# The AWS CLI that ships in the LocalStack container, with its dummy credentials.
in_localstack() {
  compose exec -T -e AWS_ACCESS_KEY_ID=test -e AWS_SECRET_ACCESS_KEY=test -e AWS_DEFAULT_REGION="$region" \
    localstack "$@"
}
# The endpoint is always on the command line. This CLI does not honour AWS_ENDPOINT_URL for every service, and a
# call without an endpoint goes to real AWS.
endpoint=http://127.0.0.1:4566
awsc() { in_localstack aws --endpoint-url "$endpoint" "$@"; }

queue_url() { awsc sqs get-queue-url --queue-name "$1" --query QueueUrl --output text; }

# receive <queue url> <file>: one long poll for one message; the file gets the JSON answer, empty if none came.
receive() {
  awsc sqs receive-message --queue-url "$1" --wait-time-seconds 2 --visibility-timeout 1 \
    --message-system-attribute-names ApproximateReceiveCount --output json >"$2"
}

# field <file> <python expression about "m", the first message>: prints it, or nothing without a message.
field() {
  python3 -I -c 'import json, sys
text = open(sys.argv[1]).read().strip()
messages = json.loads(text).get("Messages", []) if text else []
if messages:
    m = messages[0]
    print(eval(sys.argv[2]))' "$1" "$2"
}

# The CLI in the container is version 1: it takes --plaintext as it is, and prints binary results as base64.
encrypt() {
  awsc kms encrypt --key-id "$1" --plaintext "$2" --query CiphertextBlob --output text
}
# decrypt <ciphertext> <file for errors>
decrypt() {
  local out
  out=$(in_localstack sh -c 'echo "$1" | base64 -d >/tmp/ciphertext &&
    aws --endpoint-url "$2" kms decrypt --ciphertext-blob fileb:///tmp/ciphertext --query Plaintext --output text' \
    sh "$1" "$endpoint" 2>"$2") ||
    return 1
  printf '%s' "$out" | base64 -d
}

in_localstack true >/dev/null 2>&1 || die "LocalStack is not running. Run 'make cloud-up' first."
awsc s3api head-bucket --bucket "$bucket" >/dev/null 2>&1 || die "the bucket is missing. Run 'make cloud-up' first."
queue_address=$(queue_url "$queue")
dead_letter_address=$(queue_url "$dead_letter")

echo "S3: put and get with the default encryption"
awsc sqs purge-queue --queue-url "$queue_address"
object=spike/statement-$$.txt
in_localstack sh -c 'echo "spike statement" >/tmp/statement &&
  aws --endpoint-url "$3" s3api put-object --bucket "$1" --key "$2" --body /tmp/statement >/dev/null &&
  aws --endpoint-url "$3" s3api get-object --bucket "$1" --key "$2" /tmp/statement.read >/dev/null &&
  cmp /tmp/statement /tmp/statement.read' sh "$bucket" "$object" "$endpoint" && pass "the object came back unchanged" ||
  fail "put or get"
encryption=$(awsc s3api head-object --bucket "$bucket" --key "$object" \
  --query '[ServerSideEncryption,SSEKMSKeyId]' --output text)
[[ $encryption == aws:kms*"$key_id" ]] && pass "stored with aws:kms under the statements key" ||
  fail "unexpected encryption: $encryption"
versioning=$(awsc s3api get-bucket-versioning --bucket "$bucket" --query Status --output text)
[[ $versioning == Enabled ]] && pass "versioning is on" || fail "versioning: $versioning"

echo "S3 notification to SQS"
found=false
for _ in $(seq 10); do
  receive "$queue_address" "$work/message"
  body=$(field "$work/message" 'm["Body"]')
  if [[ -n $body ]]; then
    awsc sqs delete-message --queue-url "$queue_address" --receipt-handle "$(field "$work/message" 'm["ReceiptHandle"]')"
    if [[ $body == *ObjectCreated* && $body == *"$object"* ]]; then
      found=true
      break
    fi
  fi
done
[[ $found == true ]] && pass "the queue got the ObjectCreated message for the object" || fail "no notification"

echo "Redrive to the dead-letter queue"
awsc sqs purge-queue --queue-url "$queue_address"
awsc sqs purge-queue --queue-url "$dead_letter_address"
poison="poison-$$"
awsc sqs send-message --queue-url "$queue_address" --message-body "$poison" >/dev/null
counts=
for _ in 1 2 3; do
  # Received and not deleted: processing failed.
  receive "$queue_address" "$work/message"
  counts+="$(field "$work/message" 'm["Attributes"]["ApproximateReceiveCount"]') "
  sleep 2
done
[[ $counts == "1 2 3 " ]] && pass "received three times without being deleted" || fail "receive counts: $counts"
receive "$queue_address" "$work/message"
[[ -z $(field "$work/message" 'm["Body"]') ]] && pass "not delivered a fourth time" || fail "delivered a fourth time"
receive "$dead_letter_address" "$work/message"
[[ $(field "$work/message" 'm["Body"]') == "$poison" ]] && pass "the message is on the dead-letter queue" ||
  fail "the message is not on the dead-letter queue"

echo "Secrets Manager: read"
value=$(awsc secretsmanager get-secret-value --secret-id "$secret" --query SecretString --output text)
[[ $value == dev-only-* ]] && pass "read the development placeholder" || fail "unexpected secret value"

echo "KMS: encrypt and decrypt"
plaintext="spike account number"
ciphertext=$(encrypt "$key_id" "$plaintext")
[[ $(decrypt "$ciphertext" "$work/error") == "$plaintext" ]] && pass "decrypt returns what was encrypted" ||
  fail "decrypt"

echo "Restart: can a value encrypted before it still be decrypted?"
# The control: a key that AWS makes up. It must be gone afterwards, or the restart lost nothing and proves nothing.
control_key=$(awsc kms create-key --query KeyMetadata.KeyId --output text)
control_ciphertext=$(encrypt "$control_key" "$plaintext")
compose rm --stop --force localstack >/dev/null 2>&1
compose up --detach --wait --wait-timeout 300 localstack >/dev/null 2>&1 || die "LocalStack did not start again"
if awsc s3api head-bucket --bucket "$bucket" >/dev/null 2>&1 ||
  awsc kms describe-key --key-id "$key_id" >/dev/null 2>&1; then
  fail "state survived the restart, so this check proves nothing"
else
  pass "after the restart the bucket and the key are gone"
fi
compose run --rm terraform-apply apply >"$work/apply" 2>&1 || {
  cat "$work/apply" >&2
  die "Terraform did not apply again"
}
grep -E '^Apply complete' "$work/apply"
if [[ $(decrypt "$ciphertext" "$work/error") == "$plaintext" ]]; then
  pass "the earlier ciphertext decrypts with the key that has the fixed id and material"
else
  cat "$work/error" >&2
  fail "the earlier ciphertext does not decrypt after the restart"
fi
if decrypt "$control_ciphertext" "$work/error" >/dev/null; then
  fail "the control ciphertext decrypts although its key should be gone"
elif grep -qE 'NotFoundException|InvalidCiphertextException|KMSInvalidStateException' "$work/error"; then
  pass "the control key's ciphertext does not decrypt: $(grep -oE '[A-Za-z]+Exception' "$work/error" | head -1)"
else
  fail "the control decrypt failed for another reason: $(cat "$work/error")"
fi
if compose run --rm terraform-apply check >"$work/plan" 2>&1; then
  pass "a second apply would change nothing"
else
  cat "$work/plan" >&2
  fail "a second apply would change something"
fi

# Not in this milestone's Terraform: the points of the early check, through the CLI only.
echo "DynamoDB"
awsc dynamodb create-table --table-name "$table" --billing-mode PAY_PER_REQUEST \
  --attribute-definitions AttributeName=id,AttributeType=S --key-schema AttributeName=id,KeyType=HASH >/dev/null
awsc dynamodb wait table-exists --table-name "$table"
put() {
  awsc dynamodb put-item --table-name "$table" --item "$1" --condition-expression 'attribute_not_exists(id)'
}
count() {
  awsc dynamodb get-item --table-name "$table" --consistent-read --key "{\"id\":{\"S\":\"$1\"}}" \
    --query 'Item.id.S' --output text
}
put '{"id":{"S":"once"}}' >/dev/null && pass "conditional write" || fail "conditional write"
if put '{"id":{"S":"once"}}' >"$work/duplicate" 2>&1; then
  fail "the duplicate was accepted"
elif grep -q ConditionalCheckFailedException "$work/duplicate"; then
  pass "duplicate rejected"
else
  fail "the duplicate failed for another reason: $(cat "$work/duplicate")"
fi
awsc dynamodb update-time-to-live --table-name "$table" \
  --time-to-live-specification Enabled=true,AttributeName=expires_at >/dev/null
put "{\"id\":{\"S\":\"old\"},\"expires_at\":{\"N\":\"$(($(date +%s) - 3600))\"}}" >/dev/null
deadline=$((SECONDS + ttl_wait))
while [[ $(count old) == old ]] && ((SECONDS < deadline)); do
  sleep 10
done
if [[ $(count old) == old ]]; then
  echo "NOT OBSERVED: an expired item was still there after $ttl_wait s"
  # LocalStack's own trigger for its expiry job. It does not exist on AWS.
  in_localstack python3 -c 'import urllib.request as u
r = u.Request("http://127.0.0.1:4566/_aws/dynamodb/expired", method="DELETE")
print(u.build_opener(u.ProxyHandler({})).open(r, timeout=10).read().decode())' || true
  [[ $(count old) == old ]] && echo "NOT OBSERVED: still there after LocalStack's expiry trigger" ||
    echo "Observed: removed by LocalStack's expiry trigger, DELETE /_aws/dynamodb/expired"
else
  echo "Observed: an expired item was removed by itself"
fi
awsc dynamodb delete-table --table-name "$table" >/dev/null

echo
echo "Memory of the LocalStack container:"
docker stats --no-stream --format '  {{.MemUsage}}' "$(compose ps --quiet localstack)"
((failed == 0)) || die "the spike has failed checks"
echo "All spike checks passed."
