# Salah OS: when a set-up frame loses Wi-Fi

This is Dean's decision of 11 Dec 2026, for the frame app (salah-os-frame) and the site (salah-os: `js/settings.js`, `css/display.css`).

## Rule

A frame that has been set up and then loses Wi-Fi **keeps showing its home screen**. It works from what it saved: prayer times, adhans and settings. The Wi-Fi or "Just a moment" screens **never come up by themselves**, however long it stays offline.

The owner is **nudged instead**, the way Google TV does it: a red dot on Settings.

## What it looks like

- **Settings gear:** a small badge dot when the frame has no Wi-Fi. It sits where the "update ready" dot already sits (`.pf-upd .pf-gear::after` in display.css). It uses the M3 **error** colour (`var(--error)`), not the primary colour the update dot uses. Use the theme token, never a raw red (theme lint).
  - If an update is also waiting, show one dot, and the error one wins.
- **Settings home:** the same dot on the **Network & internet** row.
- **Wi-Fi row:** reads "Not connected" (it already does) in the error colour. Tapping it opens the Wi-Fi list (`network/wifi`), where the owner picks a network or types the new password.
- **When Wi-Fi is back:** every dot disappears by itself, with no message.
- **High-contrast themes:** the dot uses the theme's own accent colour, so it keeps 7:1 contrast.
- **Arabic:** the dot mirrors with the gear (it uses `inset-inline-end` already).

## When the dot shows

- The frame has had no usable connection for **2 minutes** (the same grace period the boot uses). It is not shown during normal start-up while Wi-Fi is still joining.
- Or Android reports that the saved network can't be joined (wrong password, network gone). In that case the dot shows at once.

## What the frame app provides

The site needs to know the frame's Wi-Fi state without polling a shell command. Either:
- add `SalahFrame.netState()` returning `{online, since, reason}`, where `reason` is `joining | no-network | auth-failed | not-found`, or
- send a `pf-net` event to the page when it changes.

`navigator.onLine` alone is not enough on these frames.

## Never

- No full-screen Wi-Fi or "Just a moment" page for a set-up frame. That is only for a frame never set up, or one with nothing cached to show (see salah-os-boot-animation.md, section 3).
- No reload of the page when Wi-Fi returns.
- No toast or pop-up over the display. The only signs are the Wi-Fi icon and the red dot.

## Wi-Fi icon on the display (Dean, 11 Dec 2026)

A small Wi-Fi status icon sits on the display at all times, so anyone can see at a glance whether the frame is connected. No tap is needed.

- **Where:** in the top corner next to the weather, at the end of that row (it mirrors in Arabic). Not in the middle, which belongs to the prayer times and countdown.
- **Connected:** the Material outline "wifi" icon, quiet, in the weather text's colour.
- **Offline (after the same 2 minutes) or the network fails:** it changes to "wifi_off" in the error colour. The home screen stays exactly as it is. Tapping the icon opens Settings › Network & internet › Wi-Fi.
- **While joining at start-up:** keep the last state, or no icon. Never show the off icon during the first 2 minutes.
- **Style:** Material outline style like the other icons, 2 px stroke, sized to match the weather icon so it reads across the room. Colours from theme tokens only. In the high-contrast themes it takes the theme colour at full strength.
- **Night screen:** hide the icon unless the frame is offline.
- **Wording:** none on the display, only the icon. Its accessible label is "Wi-Fi connected" / "No Wi-Fi".

**New strings need Arabic:**
- Wi-Fi connected: الواي فاي متصل
- No Wi-Fi: لا يوجد واي فاي
- Not connected: غير متصل (already in the `AR` dictionary)
