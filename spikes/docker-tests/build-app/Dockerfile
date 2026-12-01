# syntax=docker/dockerfile:1
ARG BASE=alpine
FROM ${BASE} AS builder
ARG GREETING=hello
WORKDIR /build
COPY src/ ./
RUN echo "$GREETING from builder" > out.txt && cat *.txt | wc -l > count
FROM alpine
LABEL org.example.app="demo" \
      version="1.0"
ENV APP_HOME=/app MODE=prod
WORKDIR $APP_HOME
COPY --from=builder /build/out.txt /build/count ./
COPY --chown=nobody:nobody src/a.txt data/
RUN apk add --no-cache curl >/dev/null && curl --version | head -1
EXPOSE 8080
HEALTHCHECK --interval=2s CMD test -f /app/out.txt
CMD ["sh", "-c", "cat out.txt; echo count=$(cat count); echo mode=$MODE; ls -ln data"]
