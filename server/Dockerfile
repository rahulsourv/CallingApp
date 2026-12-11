# Small static image for hosting (Render, Fly, any Docker host).
FROM golang:1.27-alpine AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY *.go ./
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /callingapp-server .

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /callingapp-server /callingapp-server
# Render has no UDP, so calls that can't connect directly use the WebSocket relay.
ENV RELAY_UDP_PORT=0
EXPOSE 8080
ENTRYPOINT ["/callingapp-server"]
