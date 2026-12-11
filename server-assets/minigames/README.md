# Minigame assets

* `plugins.json` pins the published plugin jars by URL and SHA256. `ops/install-minigame-plugins.py` installs them.
* `arenas/<Plugin>/` holds the arena definitions. `ops/install-minigame-data.py` copies them into `plugins/<Plugin>/` and replaces an `arenas` or `suelos` folder whole.
* `settings/<Plugin>.yml` lists only the settings that differ from the plugin's defaults, one `dotted.key: value` per line. The same script applies them to the plugin's `config.yml`.

Each built-in game uses a separate copy of the approved campus. The arena layouts and their plugin spawn/floor definitions place play beside the real Athey and Wendell buildings. No separate map download or race plugin is needed. See [the operations guide](../../docs/operations/minigame-server.md) for arena names, source selection and deployment.
