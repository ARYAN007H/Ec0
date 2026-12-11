# Minimal zero-knowledge ec0-relay container image (runs static musl binary)
FROM scratch
COPY ec0-relay /ec0-relay
EXPOSE 53330/tcp
ENTRYPOINT ["/ec0-relay", "--bind", "0.0.0.0:53330"]
