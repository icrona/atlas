#!/bin/sh
# Runs inside the Terraform image. /src is the code, /work holds the state and .terraform.
# Usage: run.sh apply | check | output | validate | fmt
set -eu

init() {
  cp /src/.terraform.lock.hcl /work/
  rm -f /work/*.tf
  cp /src/*.tf /work/
  cd /work
  terraform init -input=false -no-color -lockfile=readonly -plugin-dir=/opt/providers "$@" >/tmp/init.log ||
    { cat /tmp/init.log; exit 1; }
}

case ${1:-apply} in
  apply)
    init
    terraform apply -input=false -no-color -auto-approve
    ;;
  # Fails unless the resources are exactly what the code says: applying again would change nothing.
  check)
    init
    terraform plan -input=false -no-color -detailed-exitcode
    ;;
  output)
    init
    terraform output -no-color
    ;;
  validate)
    init -backend=false
    terraform validate -no-color
    ;;
  fmt)
    terraform fmt -check -diff -recursive -no-color /src
    ;;
  *)
    echo "usage: run.sh apply | check | output | validate | fmt" >&2
    exit 2
    ;;
esac
