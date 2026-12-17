CFLAGS ?= -O2 -Wall -Wextra -Werror

libglassvm_gpu_apps.so: layer.c trace.c trace.h
	$(CC) $(CFLAGS) -shared -fPIC -fvisibility=hidden -o $@ layer.c trace.c -pthread

clean:
	rm -f libglassvm_gpu_apps.so
