# TODO

## Direction

FlipCharm is a **companion first, a tool second**. Phones, watches and laptops already do the practical stuff better; what nothing else does is be always there, alive and personal. Practical features belong only as a thin layer that doesn't get in the companion's way.

Rule for every new feature: *does it make it feel more like someone lives on the screen, or does it just add another screen?* The first is a yes, the second a no.

## Quick wins (hours)

- [x] **Idle micro-animations:** random small movements when nothing is happening (blink, look around, yawn in the evening).
- [x] **Charger and battery reactions:** a short happy reaction when plugged in, a tired face and a request to charge on low battery (reuse the state behind `charm.battery`).
- [x] **Time-of-day reactions:** fresh in the morning, sleepy in the evening, quiet at night. A simple table by hour.
- [x] **`charm.mood` for Muse:** let Muse set a mood or a specific clip (task done, good news, no reply for a while).
- [x] **Quiet hours:** in a set window (e.g. 23:00–7:00) `charm.say` shows text only and nothing is spoken aloud.
- [x] **Night dimming:** after inactivity at night go to OLED minimum, pure black, muted elements (extend the existing idle dim).
- [x] **Recent messages:** swipe up to see the last 3–5 messages, to re-read a number or an address without having it read aloud again.
- [x] **Diagnostics in settings:** connection state, battery temperature, version, a test `charm.show` button. Essential with no inner display.

## Medium (days)

- [x] **Physical buttons:** long press on volume = push-to-talk, short press = stop speaking.
- [ ] **Smoother voice flow:** smoother transitions between listening and speaking.
- [x] **`charm.timer`:** Muse sets a countdown, a visual timer runs on the screen, a short voice or sound alert at the end. A Pomodoro mode on top of it.
- [x] **`charm.brightness` and `charm.dnd`:** "dim yourself", "be quiet for a while" by voice.
- [x] **Face-down mode:** screen down = instant off and mute (accelerometer).
- [x] **Lift to wake:** picking it up brightens the screen and shows time and status.
- [ ] **Quick prompts:** 3–4 big buttons on a side swipe ("What do you see?", "Weather", "Sum up my day") for when you don't want to talk.
- [x] **Custom camera prompt:** configurable default question for the quick photo instead of a fixed one (e.g. "Translate the text", "Read the ingredients").
- [ ] **Camera switching:** main / ultra-wide by swipe in camera mode.
- [ ] **Accidental touch guard:** optional double-tap or hold to wake, so it doesn't trigger in a pocket.
- [x] **Heat and charging warnings:** a discreet alert when the phone overheats on the charger or charging stops. Safety for 24/7 use.
- [ ] **Data saver:** on mobile data only text and voice, no big transfers.
- [x] **Morning briefing:** at a set time a short greeting with weather, the first calendar event and one important thing for the day.
- [ ] **Idle weather:** a small weather icon and temperature next to the avatar.

## Big (weeks, think twice)

- [x] **Launcher mode after a restart without a computer:** the app keeps itself on Samsung's cover list (OpenCover's trick), no shell helper needed.

- [ ] **Wake word:** only on the charger, light offline model. Battery, privacy and false triggers are real issues; physical buttons first.
- [ ] **Home Assistant webhook:** a local endpoint for messages on the screen (laundry done, doorbell, room temperature). LAN only, with a token.
- [ ] **Notification mirroring:** only selected notifications, read and summarized by Muse. Strict source selection, or it becomes a second noisy phone.
- [ ] **`charm.camera_snap`:** Muse takes a photo on request. Only with a clear visible indicator.
- [ ] **Other phones:** a sentence in the README, not full support.
- [ ] **Better avatar rendering:** pre-processed clips with alpha instead of realtime keying, only if the current one actually bothers someone.

## Don't

- Don't turn it into a phone replacement: no full chat, lists, browser or apps on the cover screen.
- Don't add a menu for everything: settings stay short and usable without the inner display.
- Don't open the shell or files to Muse: new `charm.*` commands stay narrow and predictable.
- Don't watch or listen silently: camera and mic only on an explicit action, always with a visible indicator.
- Don't target every phone: the Z Flip with a broken inner display is the identity.
- Don't overdo notifications: fewer messages, the right ones.
- Don't do a wake word before buttons.
- Don't promise more in the README than works: every documented feature verified on a real Flip.

## Next two weeks

1. **Life in the avatar:** idle micro-animations, time of day, charger and low battery.
2. **Quiet and night:** quiet hours, night dimming, one night test on a nightstand (check temperature and battery in the morning).
3. **Physical buttons:** volume push-to-talk and stop, face-down off.
4. **`charm.mood` and `charm.timer`:** moods for Muse, visual countdown, Pomodoro.
5. **Morning ritual:** voice briefing, idle weather and time, recent messages swipe.
6. **Home:** Home Assistant control from the Flip, quick prompts.
7. **Clean up:** diagnostics, README check, collect feedback and pick the next big step.
