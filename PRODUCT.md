<!-- impeccable:product-schema 1 -->
# TachiMeowmi Product Brief

## What it is

A personal manga reader for Android with a companion PC app. It keeps Mihon's extension engine (see `docs/CONTRACT.md`) and replaces the look, layout and reading experience with its own.

## Platforms

- Platform: android (primary). Material 3 structure, brand through theming.
- PC: a Windows launcher that opens the same library in its own window (`desktop-webui/`, `tools/windows-launcher/`). Every identity or layout change ships on both.

## Who it is for

One reader who reads daily on a phone and sometimes on a PC, wants covers and pages to be the hero, and does not want to be taught the app.

## Identity

- Cat-led hybrid: the reading-cat seal is the brand; chrome stays quiet so cover art leads.
- Bases: charcoal `#111318`, true black, paper `#FAF7F2`. Accent: the icon red. Amber means warning only.
- The cat appears at startup, in first-run setup, and in empty and loading states. Never on covers, tabs, source rows or reader chrome.
- No Mihon branding, colour themes or startup animation anywhere the user can see.

## Voice

Short labels that name the action. No subtitles that repeat a heading, no tutorial copy.

## Guardrails

- Four tabs: Home, Updates, Browse, More.
- Light, Dark, System and true black are the only appearance choices.
- 48dp touch targets, text contrast of at least 4.5:1, no clipped text at font scale 1.3.
- One authored motion moment: the startup blink and page turn.
- Tokens and component rules live in `DESIGN.md`.