CC ?= gcc
CFLAGS = -O2 -Wall -Wextra -ffreestanding -nostdlib -fno-stack-protector -fno-asynchronous-unwind-tables -fPIE
LDFLAGS = -nostdlib -static-pie -Wl,--no-dynamic-linker

all: lkernel

lkernel: lkernel.c
	$(CC) $(CFLAGS) $(LDFLAGS) -o $@ $<
	@if readelf -r $@ | grep -q 'R_X86_64_'; then \
		echo "ERROR: unexpected dynamic relocations in $@"; \
		readelf -r $@; \
		exit 1; \
	fi
	@if readelf -l $@ | grep -q 'INTERP'; then \
		echo "ERROR: unexpected PT_INTERP in $@"; \
		exit 1; \
	fi
	@ls -lh $@

test: lkernel
	./test.sh

clean:
	rm -f lkernel
