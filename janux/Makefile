CC ?= gcc
SUITE ?= all
BENCH_ARGS ?=

include janux.mk

.PHONY: all test bench clean

all: janux

janux: $(JANUX_SRCS)
	$(CC) $(JANUX_CFLAGS) $(JANUX_LDFLAGS) -o $@ $(JANUX_ENTRY)
	@if readelf -r $@ | grep -qE 'R_(X86_64|AARCH64)_'; then echo "ERROR: relocations in $@"; exit 1; fi
	@if readelf -l $@ | grep -q 'INTERP'; then echo "ERROR: PT_INTERP in $@"; exit 1; fi
	@ls -lh $@

test: janux
	CC="$(CC)" JANUX_BIN=./janux JANUX_SRC=./janux.c BUILD_DIR=./build/test SUITE="$(SUITE)" ./test/run.sh

bench: janux
	CC="$(CC)" JANUX_BIN=./janux JANUX_SRC=./janux.c BUILD_DIR=./build/test ./test/run.sh --bench $(BENCH_ARGS)

clean:
	rm -rf janux build
