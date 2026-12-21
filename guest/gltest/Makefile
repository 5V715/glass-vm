CFLAGS ?= -O2 -Wall -Wextra -Werror
XML = $(shell pkg-config --variable=pkgdatadir wayland-protocols)/stable/xdg-shell/xdg-shell.xml

glassvm-gltest: gltest.c xdg-shell-protocol.c xdg-shell-client-protocol.h
	$(CC) $(CFLAGS) -I. -o $@ gltest.c xdg-shell-protocol.c $$(pkg-config --cflags --libs wayland-client wayland-egl egl glesv2)

xdg-shell-protocol.c: $(XML)
	wayland-scanner private-code $< $@

xdg-shell-client-protocol.h: $(XML)
	wayland-scanner client-header $< $@

clean:
	rm -f glassvm-gltest xdg-shell-protocol.c xdg-shell-client-protocol.h
