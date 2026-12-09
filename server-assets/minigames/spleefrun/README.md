# Spleef, TNT Run and TNT Jump

MiniGames Core 1.0.0 by YourS4nty runs these rounds. The deployment installer fetches the published plugin from the pinned manifest. [MiniGames Core release](https://github.com/YourS4nty/MiniGames-Core/releases/tag/V1.0)

The Hill adapter registers `hill_spleef`, `hill_tnt_run` and `hill_tnt_jump` against `hill175_arenas`. It sets the arena locations through MiniGames Core, which saves them in its SQLite database. The three waiting balconies are at Y 108. Spleef uses a snow disc around X 0 and TNT Run uses red and blue wool floors around X 320. TNT Jump is centered at X 160 and uses the TNT Run lifecycle with the Hill pressure plate course layered onto it.
