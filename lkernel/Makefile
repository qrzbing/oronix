CC ?= gcc
SUITE ?= all
BENCH_ARGS ?=

include lkernel.mk

.PHONY: all test bench clean

all: lkernel

lkernel: $(LKERNEL_SRCS)
	$(CC) $(LKERNEL_CFLAGS) $(LKERNEL_LDFLAGS) -o $@ $(LKERNEL_ENTRY)
	@if readelf -r $@ | grep -qE 'R_(X86_64|AARCH64)_'; then echo "ERROR: relocations in $@"; exit 1; fi
	@if readelf -l $@ | grep -q 'INTERP'; then echo "ERROR: PT_INTERP in $@"; exit 1; fi
	@ls -lh $@

test: lkernel
	CC="$(CC)" LKERNEL_BIN=./lkernel LKERNEL_SRC=./lkernel.c BUILD_DIR=./build/test SUITE="$(SUITE)" ./test/run.sh

bench: lkernel
	CC="$(CC)" LKERNEL_BIN=./lkernel LKERNEL_SRC=./lkernel.c BUILD_DIR=./build/test ./test/run.sh --bench $(BENCH_ARGS)

clean:
	rm -rf lkernel build
