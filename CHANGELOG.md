# Changelog

## [0.3.2] - 2027-01-02

### Security

- Every site now opens under its own address, so sites can no longer read each other's cookies. Cookies saved by earlier versions are deleted in Bouquet. If you open sites in a browser, delete its cookies for `127.0.0.1` yourself.

### Changed

- Sites and their images open faster, especially when a relay is down.
- Pages you have opened before also open without a connection.
- If no relay answers, Bouquet now says so, instead of saying that the site does not exist.
- A site may ask you once more for settings or a login that it kept in cookies.

### Fixed

- Sites sometimes failed to open although the relays were working.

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
