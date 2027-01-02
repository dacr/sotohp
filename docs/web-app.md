# The web app

The interface for every device, in `web-app/`, served at `/`. The classic interface is at `/old/`, both share the API, the
write lock (PIN code) and the login. Each one has a link to the other (the classic one's header, the web app's settings).
The bookmarks of the classic interface from the time it was at `/` open the same thing in the web app
(`src/lib/classic-links.ts`), the former `/app/` addresses are redirected.

## Layout

| width                  | navigation                                             | screens                                                                                                   |
|------------------------|--------------------------------------------------------|-----------------------------------------------------------------------------------------------------------|
| below 700 px           | bar at the bottom : Photos, Search, Collections, Settings | one column, sheets coming from the bottom, details of a photo pulled up                                 |
| 700 to 1199 px         | icons on the left, every section                       | dialogs in the middle, details of a photo beside it                                                       |
| from 1200 px           | full menu on the left                                  | several columns : settings 2 to 4, map with its photos beside it, face walls with the photo of the hovered face |
| height below 480 px    | as its width says                                      | a phone held sideways : smaller tiles, the title scrolls away                                              |

- Photos : days one after the other on a phone ; on wider screens the small days stand side by side and the size of the
  tiles varies a little so that every row is filled.
- Light or dark, reduced motion : as the system says. Dates and numbers in the language of the browser.
- The same photo stays in sight when the window turns, when the size of the tiles changes and when photos arrive.

## Screens

- **Photos** : the whole timeline at once (only what is in sight is loaded), five tile sizes (pinch, or the buttons), a
  date handle to drag, go to a date or an id. Selection : long press then slide, the round box of a tile, Shift+click ;
  star, add to a portfolio, download.
- Every photo tile, the viewer and the map's card show whether the photo is starred, and whether a portfolio holds it (an
  icon, no count ; the details name the portfolios).
- **Viewer** : swipe, pinch, double tap, wheel ; pulled up for the details, down to close. Star, rotate, faces (confirm,
  name, draw a missing one, delete), edit, portfolio, similar photos, covers, download, slideshow, keyboard. A random photo
  and the photo's place on the map are one touch away at every width (greyed without a location) ; turning is in the menu.
- Sharpness : the normalized image (1920 px) as long as it has enough pixels for the screen, the original once zoomed, or
  without any zoom on a big or dense screen when the photo stays in sight for a moment. The same in the classic interface.
- **Search**, **Similar photos**, **Map**, **Persons** (with the faces to confirm), **Bags**, **Portfolios** (crop,
  erahs publication), **Clusters**, **Settings** (synchronization, operations, stores, owners, PIN code).
- The back button or gesture closes what is open (sheet, selection, slideshow, photo) before leaving a screen.
- Keyboard shortcuts listed in the settings ; Alt+PageUp / Alt+PageDown go through the sections.

## How it works

- `GET /api/medias/timeline?step=&zone=` gives the number of photos of each day in the browser's time zone (`days`) and an
  anchor every `step` photos : the page has its full height at once, the photos are read by pages from the anchors. More
  columns are used when the page would be higher than what browsers allow.
- `GET /api/media/{key}/content/tile` : a JPEG with a short side of 480 px, made at the first request then kept in the
  cache directory (`tile-480.jpg`, about 65 KB a photo).
- `GET /api/faces?inferred=true` : only the faces waiting for a confirmation.
- Server events refresh what they concern ; the connection is closed when the page is hidden for a minute, everything is
  read again after a real gap.
- A zoomed photo must not keep `will-change: transform` at rest : the browser would enlarge the drawing made before the zoom
  instead of drawing the file again (`carry` in `viewer/Stage.tsx`).
- Service worker (scope `/`, the classic interface has its own under `/old/`) : keeps the application itself, not the photos ; adds the token to the image requests
  when a login is needed.
- The places of the scroll are kept with the tab, the choices (sizes, slideshow, faces shown...) on the device.
