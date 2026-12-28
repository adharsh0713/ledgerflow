# Ledger Ink design system

LedgerFlow's visual identity: warm paper, ledger green and a sparing brass
accent, with balanced debit and credit columns as the motif. Tokens are
defined once in `src/main/resources/static/styles.css` and used across the
landing page, login page and operator console, in light and dark mode.

**Project:** LedgerFlow (simulated merchant settlement and reconciliation
engine; not a real payment gateway or bank)
**Direction:** Ledger Ink, with dark mode

## Global Rules

### Color Palette, light

| Role | Hex | CSS Variable |
|------|-----|--------------|
| Background, warm paper | `#FAF9F6` | `--bg` |
| Surface | `#FFFFFF` | `--surface` |
| Surface muted, sidebar | `#F1EFE9` | `--surface-2`, `--sidebar` |
| Ink | `#14201B` | `--ink` |
| Muted text | `#4A5A52` | `--muted` |
| Border, ruled lines | `#D8D2C4` | `--border` |
| Ledger green, primary | `#0F6B4F` | `--accent`, `--accent-text` |
| On primary | `#FFFFFF` | `--accent-ink` |
| Soft green | `#E3F2EC` | `--accent-soft` |
| Brass, sparing | `#A16207` | `--brass` |

### Color Palette, dark

Flat grounds only. Ledger Ink at night.

| Role | Hex | CSS Variable |
|------|-----|--------------|
| Background | `#131209` | `--bg` |
| Sidebar | `#181818` | `--sidebar` |
| Surface | `#1F1F1F` | `--surface` |
| Surface muted | `#272727` | `--surface-2` |
| Ink | `#F5F2EA` | `--ink` |
| Muted text | `#C9C4B8` | `--muted` |
| Accent text | `#5ED3A6` | `--accent-text` |
| Soft green | `#14352A` | `--accent-soft` |
| Brass | `#E3B341` | `--brass` |

Every text and background pair in both modes measures at least 4.5 to 1.
Status chips keep text labels in both modes and change tint per theme.
No background gradients in either mode. The one allowed gradient is hero
heading text, `#000000` to `#666666` in light and `#FFFFFF` to `#9B9B9B`
in dark.

### Typography

- **Primary:** Manrope 400 to 700. No italics, no 900 weight.
- **Data only:** Geist Mono for amounts, references and identifiers.
- **Scale:** Tailwind type scale steps only, named text styles in `styles.css`.

### Spacing

Spacing tokens only: 0, 2, 4, 8, 12, 16, 24, 32, 40, 48, 64, 80, 96 px.
Tailwind radii only. Sentence case. No hyphens in copy where avoidable.

### Identity

Balanced debit and credit columns are the motif: brand mark, hero journal
entry, settlement waterfall, ledger entry cards with a balanced indicator.
Console navigation is a grouped sidebar, Operate, Money, Govern, role
filtered from permissions, collapsing to a menu on small screens.

### Motion

Motion curve `cubic-bezier(0.22, 1, 0.36, 1)`, 300ms for colour and hover,
500ms for layout. Tagline reveal on the landing. Reduced motion respected.

## Anti-Patterns (Do NOT Use)

- Background gradients, glass or blur as decoration
- Invented facts, testimonials, customers or metrics
- Native prompt or confirm dialogs for money or admin actions
- Truncated references that cannot be copied back into lookup
- First page counts labelled as account totals
- Emojis as icons

## Pre-Delivery Checklist

- [ ] Contrast at least 4.5 to 1 in light and dark
- [ ] Focus visible in both modes, skip link present
- [ ] No horizontal scroll at 390px or 1440px
- [ ] Verified numbers only, simulated money stated plainly
