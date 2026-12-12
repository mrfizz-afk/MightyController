# Design System — OneControll

## Visual Direction
OneControll is an **Operate-mode** desktop and mobile utility designed for evening living-room and desk use. It uses a quiet, restrained matte-graphite palette with crisp 1px hairlines and a single functional **signal-teal** accent reserved strictly for live connection state and primary actions.

## Color Tokens (`ui/theme.slint`)

| Role | Token | Hex | Usage |
|---|---|---|---|
| Canvas | `bg-canvas` | `#0E1116` | Main window background & inset list items |
| Navigation Rail | `bg-rail` | `#131720` | Left sidebar shell |
| Surface Panel | `bg-surface` | `#161B24` | Primary workspace containers |
| Elevated Control | `bg-elevated` | `#1D2430` | Secondary buttons, progress tracks |
| Subtle Border | `border-subtle` | `#232A36` | 1px panel borders & dividers (single elevation declaration) |
| Strong Border | `border-strong` | `#333D4F` | Interactive control outlines & inputs |
| Primary Ink | `text-primary` | `#F1F5F9` | Headings, active labels, data values |
| Secondary Ink | `text-secondary` | `#A3B1C6` | Descriptions, inactive navigation |
| Muted Ink | `text-muted` | `#76859B` | Timestamps, metadata labels |
| Primary Accent | `accent` | `#2DD4BF` | Primary CTA fills, active nav/connection indicators, PIN |
| Accent Surface | `accent-muted` | `#13302E` | Selected rail item background, status banners |
| Success | `success` | `#22C55E` | Connected phone & completed transfer states |
| Warning | `warning` | `#F59E0B` | Waiting state & destructive power-action badges |
| Danger | `danger` | `#F87171` | Revoke, stop stream, and destructive action triggers |

## Typography & Scale
- **UI Sans:** Platform system UI sans-serif at a tight 1.15–1.2x product scale (`11px`, `12.5px`, `14px`, `16px`, `20px`, `26px`).
- **Data Monospace:** `Consolas` used strictly for technical data: 6-digit pairing PIN, LAN IP:Port, file paths, command strings, and timestamps.

## Layout & Components (`ui/components.slint`, `ui/icons.slint`)
- **Shell:** Fixed 224px left navigation rail (`Connection`, `Remote & Screen`, `File Share`, `Commands`) with persistent LAN host status footer, separated by a 1px hairline from the scrollable workspace.
- **Icons:** Custom 24×24 vector `Path` icons (`stroke-width: 1.8px`); zero Unicode/emoji stand-ins.
- **Motion:** Functional 150–160ms `ease-out` transitions on hover, focus borders, and toggle switches.
- **Empty & Interactive States:** Every view includes explicit empty states guiding next steps and hover/pressed/disabled states on all controls.
