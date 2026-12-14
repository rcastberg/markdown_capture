# Markdown Capture Resubmit (Obsidian plugin)

Resubmit a Markdown Capture note from Obsidian, as the Android app's capture-detail screen does.
It re-analyses the note's photos with another tab (provider, model and prompt), and can replace
the original note.

## Use

Open a capture note and run **Resubmit capture** from the command palette, or right-click the note
in the file explorer. The command only appears for notes that have a `_resources/<note-name>/`
folder with `image.jpg` or `image-N.jpg` next to them.

- **Tab**: the plugin has its own tabs, configured in its settings. The defaults are the same as
  the app's (Capture, Detail, Transcribe).
- **Replace original note**: the new note keeps the original's date prefix. The original note and
  its `_resources` folder move to the trash only after the new note has been written. If the
  analysis fails, nothing changes.

Like the app, it sends the note's `context:` frontmatter again, keeps the stored
`latitude`/`longitude`, and asks the model for the filename.

## Differences from the app

- API keys and tabs are configured separately in the plugin's settings. The app keeps its
  settings in DataStore on the phone, so the plugin cannot read them. Keys are stored in
  `.obsidian/plugins/markdown-capture-resubmit/data.json`, which syncs with the vault.
- A failed analysis never writes a note, even when not replacing. The app would save a
  "> Analysis failed" note.
- The original note goes to the trash (system trash, or `.trash` on mobile) instead of being
  deleted.
- Place and address are copied from the old note. Nominatim is called only when they are missing,
  or always if you turn on "Look up place again".
- Captures resubmitted here are not added to the app's history list.
- When replacing, if the model picks a different filename, links to the old name are not updated.

## Build and install

```bash
npm install --include=dev      # NODE_ENV=production on Utgard would otherwise skip the dev deps
npm run build                  # → main.js
P=~/RenesVault/.obsidian/plugins/markdown-capture-resubmit
mkdir -p "$P" && cp main.js manifest.json "$P"/
```

Then enable it under Settings → Community plugins. The vault sync carries it to other devices
(the plugin is not desktop-only).

The prompts and the FILENAME/context wording in `src/llm.ts` are copied from the app's
`LlmClient.kt`. Change both together.
