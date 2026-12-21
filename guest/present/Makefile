CFLAGS ?= -O2 -Wall -Wextra -Werror -mstrict-align
PROTOCOL = wlr-screencopy

glassvm-present: present.c $(PROTOCOL)-protocol.c $(PROTOCOL)-client-protocol.h scfb.h
	$(CC) $(CFLAGS) -D_GNU_SOURCE -I. -o $@ present.c $(PROTOCOL)-protocol.c $$(pkg-config --cflags --libs wayland-client)

$(PROTOCOL)-protocol.c: wlr-screencopy-unstable-v1.xml
	wayland-scanner private-code $< $@

$(PROTOCOL)-client-protocol.h: wlr-screencopy-unstable-v1.xml
	wayland-scanner client-header $< $@

clean:
	rm -f glassvm-present $(PROTOCOL)-protocol.c $(PROTOCOL)-client-protocol.h
