# Changelog

## [0.3.1] - 2026-12-31

### Security

- Bouquet now checks the author's signature on the data it gets from relays. A relay can no longer show you a forged site under someone else's name.

### Changed

- The site list appears much sooner, because Bouquet no longer waits for relays that are down.
- The default relay `relay.nostr.band`, which has stopped working, is replaced with `relay.ditto.pub`.

### Fixed

- Some sites showed their HTML source or lost their styling when a server sent the wrong file type. They now display correctly.

## [0.3.0] - 2026-12-30

### Fixed

- Sites opened in the browser keep working while Bouquet is in the background.
