# 1.5.0

**One file for every version**
- The mod is now a single download for Minecraft 1.21.11, 26.1.x, 26.2, 26.3 and 26.4
  (26.4.1 included). It picks the right build when the game starts. Remove any older
  EarthMC Map Addon jar from your mods folder first.

**Ruined towns**
- Towns that fall into ruin stay on the map, drawn in the map-mode colour. Hover them,
  right-click them, search for them, or pick the new Ruins map mode. They are checked
  every ten minutes while a map is open, and nothing about them is saved to disk.

**Filters**
- A search filter now shows only what it matches: the other towns, their stars and the
  players leave the map, and the matches are drawn bolder. `m:` filters by map mode, as
  in `m:ruins` or `m:public,open`. The bar has a clear button.
- Filters and archive dates stay in your search history.

**Info panel**
- Falling: towns whose mayor reaches 42 days offline within two weeks, sorted by date,
  chunks or balance, with the ones you could snipe marked.
- Checkup: every town in a nation, riskiest first - about to fall, overclaimed, or
  about to lose residents.
- Town and nation pages list when each resident will be purged.

**Archive**
- Archived days load much faster: the list of saved copies is read first, days you have
  loaded are kept, and the days the arrows lead to are fetched ahead. The banner shows
  progress, and clicking it cancels.

**Update notices**
- When a new version is out you get one popup with its full changelog, then a chat line
  at most once a day. Turn it off under Settings > General > Update Notices.

**Map**
- The map image is drawn with sharp pixels when zoomed in, and stays smooth when zoomed
  out. Thanks to jig1 on GitHub, who suggested it and wrote the first version
  ([pull request #5](https://github.com/JR1258/EarthMC-Map-Addon/pull/5)).

**Fixes**
- A blank map file from EarthMC, as during a server restart, no longer wipes the claims.
  They stay on screen until a good file arrives.
- Map modes, filters and hover cards no longer show town details from days or weeks ago:
  towns on screen are refreshed every 30 minutes.
- The search bar's expand button works at UI Scale 80% and below.
- Picking your API key up from chat ignores lines of dashes, such as a shop's info box.
- A damaged settings file is kept beside the new one instead of being overwritten, so
  your API key and favourites can be recovered. Settings are now saved in one step.
- The Ice Highways layer no longer retries its download every frame while offline.
- The alliance list refreshes every 30 minutes, with its requests spaced out.
- The dashboard, nation bonus and overclaim estimates try again after a failed lookup
  instead of giving up for the session.
- Falling and the town leaderboards cover every town, not just the world on screen.
- The minimap frame colour and waypoint settings follow the Xaero profile you use.
- Fewer repeated warnings in the log during outages, and the last-seen player list is
  saved once a minute and on exit instead of every few seconds.
- 26.3: the chunk counter can be dragged again.
- 26.4: the town popup's buttons light up on hover.

Available for Minecraft **1.21.11**, **26.1.x**, **26.2**, **26.3** and **26.4**, in one file.
