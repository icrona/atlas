# The Terraform that applies this folder, in CI and on a developer's machine alike.
ARG TERRAFORM_IMAGE
FROM ${TERRAFORM_IMAGE}

# The provider is downloaded once, while building, and checked against the lock file on every init. So a running
# container needs no internet. The layer is rebuilt only when these two files change.
COPY versions.tf .terraform.lock.hcl /mirror/
RUN cd /mirror && terraform providers mirror /opt/providers && rm -rf /mirror

# A new, empty volume on /work takes this owner. The state and the working files live there.
RUN install -d -o 65532 -g 65532 /work
COPY *.tf .terraform.lock.hcl run.sh /src/

USER 65532:65532
ENV HOME=/tmp CHECKPOINT_DISABLE=1 TF_IN_AUTOMATION=1
ENTRYPOINT ["/bin/sh", "/src/run.sh"]
CMD ["apply"]
