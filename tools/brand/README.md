# Brand assets

The reading-cat seal is generated, not hand-edited.

- `trace.py` traces the cat from the source artwork (`icon.webp`, kept outside the repo) into vector paths.
- `gen.py` writes every asset from those paths: Android vectors (launcher foreground, monochrome, notification glyph, animated startup), launcher PNGs, web icons and favicon, and the Windows `.ico` (16 to 256 px).

Both scripts use absolute paths from the machine they were written on; edit the paths at the top before running. Outputs live in:

- `app/src/main/res/drawable/`, `app/src/main/res/mipmap-*/`
- `presentation-core/src/main/res/drawable/ic_meowmi_mark.xml`
- `desktop-webui/icons/`
- `tools/windows-launcher/tachimeowmi.ico`

Colours: seal red `#D32426`, launcher tile blue `#2D80C1`. See `DESIGN.md`.