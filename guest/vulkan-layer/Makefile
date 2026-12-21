CFLAGS ?= -O2 -Wall -Wextra -Werror
SOURCES = layer.c memory.c divisor.c keep.c trace.c

libglassvm_gpu_apps.so: $(SOURCES) memory.h divisor.h keep.h trace.h
	$(CC) $(CFLAGS) -shared -fPIC -fvisibility=hidden -o $@ $(SOURCES) -pthread

memory_test: memory_test.c memory.c divisor.c keep.c memory.h divisor.h keep.h
	$(CC) $(CFLAGS) -o $@ memory_test.c memory.c divisor.c keep.c -pthread

check: memory_test
	./memory_test

clean:
	rm -f libglassvm_gpu_apps.so memory_test
