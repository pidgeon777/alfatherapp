# Device appearance API

`app.hermesandroid.devices` stores cosmetics, not connections. Always pass the existing server ID: never derive one from a label or URL. `DeviceLooks(context).get(id)` reads Compose snapshot state; `save(id, look)` and `remove(id)` invalidate all live readers. No API enumerates devices or selects the active connection.

## Card and editor

- Render `DeviceArtwork(id, looks.get(id), modifier)` in the card's clipped image bounds. An absent, corrupt or missing thumbnail gives deterministic artwork without network access.
- Both the card's `onLongClick` and the overflow button set **the same** `editingId`. Render one `DeviceAppearanceEditor` keyed by that ID. A normal card tap retains its connection/navigation action.
- `onSave = { looks.save(id, it) }` must persist **before returning**. The editor then calls `onDismiss`. `onDismiss` clears `editingId`. Keep all callbacks bound to the captured ID, not to the subsequent active device.
- `onConnection` opens the shared secure connection editor. `onRemove` **requests** the existing confirmed delete flow. The sheet dismisses before these callbacks. Only call `looks.remove(id)` after connection removal is confirmed and succeeds. No password, URI permission or image bytes enter connection settings.

## Screen integration

```kotlin
// Authenticated device root, outside the page stack (including its animated exits).
val looks = remember(context) { DeviceLooks(context) }
val look = looks.get(activeId)
ProvideDeviceBackdrop(activeId, look, chat = false) {
    // Existing device pages and their nested Backdrops inherit this provider.
    // Wrap only the persistent ChatScreen subtree in the following override:
    ProvideDeviceBackdrop(activeId, look, chat = true) { /* ChatScreen(...) */ }
}
```

`CHAT` is for the persistent chat subtree, not a mutable `graph.page == null` flag on the entire stack: the underlying chat remains composed during page transitions. `DEVICE` includes chat and device pages; `CARD` is the default and affects no page. Do not wrap login, other devices, or the device picker in the active device provider.

The chat at base `619241382585` draws its own `Backdrop` immediately under the transparent message list (`ChatScreen.kt:209`), so placing a photo behind `ChatScreen` cannot work. The main page layer (`MainActivity.kt:265`), nested Settings subpage (`SettingsScreen.kt:68`), bot room and live call use the same `Backdrop`. A provider around *only the sibling backdrop* does not propagate to these children: wrap their containing subtree. Any new fullscreen opaque page should draw `Backdrop` as its own first child. Keep opaque foreground cards and dialogs for readability.

`ProvideDeviceBackdrop(..., contrast = .70f)` draws the matte first, cropped artwork second and the canvas-colored scrim last (opacity clamped to 0.50–0.84). When unconfigured/unreadable it draws the normal matte. Card and chat share the same orientation-independent normalized focal point, centered by default.

## File lifecycle

The SAF picker asks for one local still image and takes no persistent grant. On IO the decoder validates encoded bytes (20 MiB), format, animation, header dimensions (16,384 per axis, 48 MP total), applies EXIF orientation, fits within 1,600 px, and encodes a JPEG and 420-px thumbnail without source metadata. Both are private under `noBackupFilesDir`; the temporary original is removed. New tokens are draft-owned until save; dismiss, supersede, remove and process recovery never require deleting a user's source document. At next access for a device, orphaned files from a previous process are pruned. RAM retains a bounded 4 MiB thumbnail LRU and at most one full wallpaper cache entry. No upload, network client, broad storage permission, dependency or manifest change.
