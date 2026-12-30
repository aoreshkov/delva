# Changelog

All notable changes to Delva Tools, the IntelliJ plugin, are documented in this file. The format is based on
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to
[Semantic Versioning](https://semver.org/spec/v2.0.0.html). A version's minor is that of the Delva release it bundles.
Each version's section becomes the plugin's change notes on JetBrains Marketplace.

## [Unreleased]

### Added

- Screen readers hear the line under the **Search** and **Types** forms change, such as "No hits." or why a search
  failed, and each list of stores, documents, hits or objects has a name they read out.
- The **Search** and **Types** forms' fields, boxes and **Explain** have mnemonics.

### Changed

- A store outside the project is listed in the workspace file, which isn't shared, rather than in `.idea/delva.xml`.
  A store inside the project is still shared there, and one outside it that `delva.xml` names is no longer listed.
- Messages spell out "could not", "cannot" and "is not", as the IDE's own do.

### Fixed

- A store's directory, writer or document key with `<` or `&` in it shows as it's named in the store's details, which
  read it as HTML before.
- **Remove Store** closes a store that is still being opened, which before stayed open, holding its files, until the
  project closed.
- A store deleted and created again with other options is read again, rather than failing until it was removed from the
  list and added again, and the files of a deleted store are no longer kept open.
- Opening a hit listed before the store was reset says that the document no longer has it, rather than failing with an
  internal error.
- Notifications show a key, a directory or a message with `<` or `&` in it as it is, rather than read it as HTML.
- Opening a large document twice before it was read shows it in one editor tab, not two.
- Screen readers hear why a store's documents could not be read.
- The **Types** tab lists the rest of a page's objects when a document among them is deleted while it is read, rather
  than failing, or staying at "Loading…" after the store was reset.

### Security

- A project the IDE doesn't trust no longer has its first store opened when the **Delva** tool window shows, and a
  store `.idea/delva.xml` names outside the project is not listed, so a cloned repository can't make the IDE read
  files, or connect to a network share, of its choosing.

## [0.5.0] - 2026-12-06

### Changed

- Built on Delva 0.5.0.
- **Show Problems** names a damaged document once on a line that already names it, and a vector search shows a
  distance of zero as 0 rather than 0.000.

### Fixed

- **Stop** ends a search that reads many documents between two hits, which before read on to the next hit, or to
  the end of the store.

## [0.4.0] - 2026-11-20

### Added

- The tool window shows a store's vector field: its path, dimensions and metric, and whether every document has a
  vector.
- **Verify Store** reports damage to a store's vector index.
- The **Search** tab searches a store with a vector field by vector, listing the documents nearest to a vector with
  their distances, and **Find Similar Documents** searches by the vector of the document selected.

### Changed

- Built on Delva 0.4.0, so the plugin reads stores created with a vector field, which are in format 2.
- A search the store refuses says what the store found, and for a range too wide or a key the store doesn't index,
  what to do instead, in the plugin's own words.

## [0.3.0] - 2026-11-01

### Added

- **Add Store…** warns when a directory holds no store, or one in a format this version doesn't read, and suggests
  **Verify Store** for a damaged one.

### Changed

- Built on Delva 0.3.0.
- A store in another format names its format and the formats the plugin reads, rather than a Delva version.

## [0.2.0] - 2026-10-30

### Added

- The **Delva** tool window lists a project's stores, saved in `.idea/delva.xml`, and shows what the selected one
  holds: its documents, deleted documents and the process that has it open as its writer.
- The tool window lists the selected store's documents a page at a time, in key order or id order, and opens one in a
  read-only JSON editor; it offers to exclude a store inside the project from indexing.
- The tool window's **Search** tab searches a store read-only, as a Delva 0.2 secondary, by RFC 9535 JSONPath, with a
  filter on each document's root, or by a key and value; it lists the hits a page at a time and opens each in a
  read-only JSON editor, and **Explain** shows how the store would find a JSONPath search's documents.
  **Search Delva Store…** in the Tools menu opens it.
- The tool window's **Types** tab lists the types assigned in a store and the objects of each; **Compare** shows two
  selected documents or nodes in the IDE's diff viewer; **Verify Store** checks every byte of a store in the background.
- The plugin has its own logo, and the IDE's error reporter sends an exception in the plugin to its maintainer
  through JetBrains Marketplace.

[Unreleased]: https://github.com/aoreshkov/delva/compare/delva-tools-v0.5.0...HEAD
[0.5.0]: https://github.com/aoreshkov/delva/releases/tag/delva-tools-v0.5.0
[0.4.0]: https://github.com/aoreshkov/delva/releases/tag/delva-tools-v0.4.0
[0.3.0]: https://github.com/aoreshkov/delva/releases/tag/delva-tools-v0.3.0
[0.2.0]: https://github.com/aoreshkov/delva/releases/tag/delva-tools-v0.2.0
