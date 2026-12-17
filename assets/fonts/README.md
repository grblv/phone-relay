# Font sources and artwork attribution

Android uses its offline system `sans-serif` family (Roboto on standard Android;
OEM devices may substitute their own font) for text, with `sans-serif-medium` for
titles and headlines, and the offline system `monospace` family only for the
receiver address field. No custom font files, font downloads, or font dependencies
are needed.

The web dashboard uses the system sans (`system-ui`, then `-apple-system`,
`Segoe UI`, `Roboto`, `sans-serif`) for text and the system monospace
(`ui-monospace` and its platform equivalents) for browser IDs and the connection
debug log. It requests no font from Google Fonts or any other host.

## Branding arrow

The shared branding arrow is the DM Sans bold U+2197 glyph at 25px, centered by its
outline bounds on a 35px lime disc. Its outline is included directly in the SVG
and Android vector assets, so icons do not require font loading. Preserve
`DM-Sans-OFL.txt` when redistributing these assets, even though the Android DM Sans
TTFs and font-family XML have been removed.

The [DM Sans variable TTF](https://github.com/google/fonts/blob/main/ofl/dmsans/DMSans%5Bopsz,wght%5D.ttf)
used for the artwork was downloaded from Google Fonts on 2026-10-30. Source SHA-256:

```text
8cd08d97e89c24d0aa92edd2f0f4c8ee6195eee9b7c9f154865a58b02f0c1c0d  DMSans[opsz,wght].ttf
```
