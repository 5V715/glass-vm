CFLAGS ?= -O2 -Wall -Wextra -Werror

libglassvm_gpu_apps.so: layer.c
	$(CC) $(CFLAGS) -shared -fPIC -fvisibility=hidden -o $@ $< -pthread

clean:
	rm -f libglassvm_gpu_apps.so
