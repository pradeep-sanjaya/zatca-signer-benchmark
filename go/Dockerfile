# syntax=docker/dockerfile:1
# ---- build: Go on Alpine, static binary ----
FROM docker.io/library/golang:1.25-alpine AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY cmd cmd
COPY internal internal
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /zatca-signer ./cmd/zatca-signer

# ---- runtime: plain Alpine ----
FROM docker.io/library/alpine:3.25
RUN adduser -S -D -H -u 10001 app
COPY --from=build /zatca-signer /usr/local/bin/zatca-signer
USER app
ENV PORT=8080 \
    ZATCA_DEVICE_CERT_PATH=/keys/cert.pem \
    ZATCA_DEVICE_KEY_PATH=/keys/private-key.pem
EXPOSE 8080
ENTRYPOINT ["/usr/local/bin/zatca-signer"]
