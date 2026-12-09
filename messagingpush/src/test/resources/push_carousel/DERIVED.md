# Derived fixtures, not services' copies

These are the services push story contract fixtures from `claude/push-stories-contract` at `f235c7856a`, renamed by a text transform for the carousel rename (2026-12-09), before services committed its renamed fixtures:

- `cio_story` → `cio_carousel`, `story` → `carousel`, `pages` → `cards` (as keys, inside the `cio_carousel` string and in error paths), `story_size` → `carousel_size`, `io.customer.push.story.v1` → `io.customer.push.carousel.v1`.
- File names, `name` and `description` fields and image URLs are unchanged, and `size` values aren't recomputed.

Replace this folder's JSON files with services' renamed copies, byte for byte, and delete this file once services commits them.
