# Limits and requirements

What the platform allows, what it does not, and what each feature needs from you. Facts about
Android were checked against the SDK itself (API 36 to 37.2), official documentation and AOSP
sources in November 2026. Items that could not be confirmed are marked **unverified**.

## What the app asks you, and what it does not (since 5 December 2026)

This section is the rule. Where an older paragraph below says the app "asks you every time" for
something not listed here, this section wins.

**The app asks you only before:**
1. a message, a call or an email to a person (the tap that sends or calls, in the messaging,
   email or phone app);
2. buying or paying;
3. dangerous settings pages: factory reset, lock screen, passwords and biometrics, removing an
   account, and the pages for device admin, accessibility, notification access, installing
   unknown apps and default apps.

Everything else runs without asking: JavaScript, file writes and deletes in the workspace and
in picked folders, shell commands, opening apps and links, and screen control of ordinary apps.
Each such action is written to the activity log as "Done without asking". Agents are told the
same: "You do not need permission for anything except messages to people, purchases/payments
and dangerous settings; those wait for the owner."

**Never done, refused without asking you:** typing into a password field, operating the lock
screen, and controlling AI Control Center itself (also through Settings). Android's own system
dialogs (installing or removing an app, permission prompts) stay Android's: you answer them.

**Still in place:** the phone operator master switch, Local-only mode, Stop, the activity log,
the workspace confinement, the size and time limits of a single tool (a script, a shell command),
the refusal of Android's system commands in the shell and the repeat guard there, today's limits
for cloud models (money, model answers, tokens), and "Ask me before each shell command" when you
turn it on. Grants you gave before are kept but no longer needed; a request that was still
waiting for you when this version started is closed as allowed and logged.

**No count or time limits on work.** There is no limit on tasks or messages per objective, model
or tool calls per task, questions to teammates, revision rounds, attempts, delegation depth, or
time, for any team, in the cloud or on this phone. Older settings that held such numbers still
load and are not used. What stops work: your Stop, Pause and Cancel; today's limits for cloud
models; and the stuck-loop guards: an agent that makes the same tool call, or the same short cycle
of up to 5 calls (read the screen, tap Next, nothing changes, again), with the same arguments and
the same answers 3 times in a row is stopped ("going round in circles"); a step that fails
the same way 3 times in a row is not tried again; a reviewer that asks for the same changes, or
rejects for the same reasons, twice in a row hands the result to the Director. The objective
screen shows that the team is working and for how long. When Local-only mode blocks the team's
cloud models, the objective pauses once and says so at the top ("Turn off Local-only in
Settings, or use your on-phone team"), with no attempt used.

## 1. Where this was built, and what that means

| Finding | Consequence |
|---|---|
| Cloud Linux container, 4 vCPUs, 15 GB RAM, JDK 21. No phone attached, no GPU, no hardware virtualisation | Nothing was run on your phone. Hardware capability is measured by the app itself at runtime (Settings > Device) |
| Android SDK installed for the build: platforms 36 and 37.2, build-tools 37 | The app compiles against Android 17 APIs (required by current AndroidX libraries) and targets Android 16 behaviour (`targetSdk 36`); minimum is Android 9 (`minSdk 28`) |
| An Android 14 emulator runs under software emulation only: about 7 minutes to boot, minutes per install | Used for a small set of smoke tests (start-up, keystore, database encryption). Too slow for broad UI testing |
| Unit and UI tests run on the JVM (JUnit, Robolectric, screenshot tests) | This is where almost all verification happens |
| Existing repositories: `runecompanion` is a Compose app with memory and "brain" screens; `rune-companion` was an empty stub; `arcane-bazaar` is a Godot game | The new app lives in `rune-companion`. The existing app has no node-link memory graph and its memories are not linked to each other, so there is no existing graph format to conform to. The memory engine therefore defines a neutral export format and a bridge interface |

## 2. What Android does not allow

A normal app cannot do these. The app does not attempt them.

| Wanted | Reality | Supported route instead |
|---|---|---|
| Control an installed AI app and read its answers | No API. Share, "process text", assistant and deep-link intents only open that app's own UI with your text; its reply stays there | Register the vendor's API as a provider, or run a local model. Or, with your per-app authorisation, operate the app's screen through the accessibility service |
| Call other apps' App Functions (Android 16+ structured app actions) | Reserved for system assistants. The permission is privileged on Android 16 and 17.0; on 17.2 a system allowlist still applies | None for a sideloaded app. Whether the 17.2 allowlist ever admits ordinary apps is **unverified** |
| Use Android's built-in "computer control" for AI assistants | Reserved for pre-installed assistants | Accessibility service on the real screen |
| Read another app's private files, databases or tokens | Blocked by the app sandbox, also for all-files access | That app's own export or share feature, or what is visible on screen |
| Read password fields, secure windows (banking, DRM), or views an app marks as sensitive | Hidden from accessibility services that are not assistive tools. On Android 16+ gestures onto such views are dropped | None. The agent hands back to you |
| Grant itself permissions or special access | Only you can toggle these in system settings | Tools > All tools shows whether Android allows photo access, "Install unknown apps" and Termux commands, and opens Android's own permission dialog or the exact settings page; you decide there. The operator never drives Android's permission dialog or the installer; it may use the Settings app, and its dangerous pages ask you first |
| Install or uninstall apps silently | Every first-time install and every uninstall shows a system confirmation | The system dialog, after the app's own confirmation |
| Complete purchases | No API | The agent can navigate to the purchase; the final confirmation is yours |
| Run downloaded or generated native programs | Blocked for apps targeting Android 10+ on Android 10 and later. On Android 9 a program saved in the workspace can still be run by a shell command | An embedded JavaScript sandbox, shell scripts with system tools inside the app sandbox, or Termux through its official `RUN_COMMAND` intent |
| Read notifications, SMS, call log, contacts, calendar without permission | Each needs its own permission or special access | Could be added later as separate, individually granted capabilities |
| Capture the screen without consent | Blocked | Screenshots of an authorised app through the enabled accessibility service (Android 11+), saved to the workspace |
| Unlock the phone or answer a biometric prompt | Blocked, and out of bounds | The run pauses while the phone is locked |
| Toggle Wi-Fi, Bluetooth, mobile data, or change secure settings | Blocked | Opening the relevant settings panel for you |
| Work with Advanced Protection on (Android 17) | Android disables accessibility services that are not assistive tools, and blocks sideloading | Everything except the accessibility operator keeps working; the app says so instead of sending you to Settings |

Declaring the app an "accessibility tool" to see sensitive views or survive Advanced
Protection would be a false declaration that defeats a security control. The app does not
do it.

## 3. What each feature needs

| Feature | Needs | Notes |
|---|---|---|
| Registry of AI apps, agent creation, dashboard, activity log | Nothing | Works offline |
| Cloud models | An API key per provider and internet access | Prompts and conversation go to that provider. Each provider and model is labelled "cloud", and every call is logged as data leaving the device |
| Models on your network (Ollama, LM Studio, llama.cpp server on a computer) | The server's address; the phone on the same network | Labelled "local network". Plain `http://` is allowed only for private and loopback addresses |
| Models on the phone through a local server (for example Ollama in Termux) | Termux and a model that fits the phone's memory | Labelled "on device". Speed depends on the chip |
| Models run inside the app from an imported file | A model file in a supported format, enough RAM and storage | Planned through Google's LiteRT-LM runtime. Device suitability is estimated in Settings > Device. Inference could not be exercised in the build environment |
| Gemini Nano through Android's AICore | A supported device with AICore | Planned as an optional provider; device support varies and is **unverified** per phone |
| The built-in simulator | Nothing | A deterministic stand-in for trying the pipeline. It is not a model and says so |
| Semantic memory search | Nothing by default | Ships with an offline text-similarity embedder. A provider's embedding model can replace it for better recall, which sends memory text to that provider |
| Director and multi-agent work | At least one usable model. Tool-calling models work best | Models without tool calling use a prompted protocol and are less reliable |
| Files in the app's own workspace | Nothing | |
| Files and folders in shared storage | You pick each folder once with Android's folder picker, in Tools > Folders | The app does not ask for "All files access": a picked folder gives the same reach with narrower access. `Android/data` and other apps' private folders stay out of reach either way |
| Photos and media | The media permission, or "selected photos" on Android 14+ | Allow it, or change the selection, from Tools > All tools > Photos and videos |
| Opening apps, sharing to apps, opening links | Nothing | Web addresses, map links and other links open at once; payment links ask you first and name the app that opens it, and so does the tap that sends or calls in the app a link opens. Local-only mode blocks links, sharing a text or a workspace file, and preparing an email, a text message or a call, because the app that receives them may send them on. Outside that mode each of these is in the activity log as data leaving this app: which agent, in which task, to which app, what kind and how much, never the content |
| Operating other apps' screens | You turn on Screen control in Settings, enable the app's accessibility service in Android settings, and authorise each target app in Tools > Screen | See section 4 for the extra step on sideloaded apps |
| Scripts | Nothing for the JavaScript sandbox and in-sandbox shell. Termux, with `allow-external-apps=true` in its properties and the `RUN_COMMAND` permission granted (from Tools > All tools > Scripts), for full command-line tools | Shell and Termux commands can use the internet, so local-only mode blocks them, and each run is logged as possible data leaving the phone |
| Being told that an agent waits for your answer, or is operating an app's screen | Notification permission (Android 13+). The app explains and asks when you turn the phone operator on, or at the first start with it already on | Without it, requests still wait in Approvals and in the chat or task that asked, and are refused if nobody answers in time. Approvals and Tools then show a warning with a button to Android's notification settings; requests that are waiting get their notification once you allow them |
| Long runs while the screen is off | Notification permission (Android 13+). Exempting the app from battery optimisation helps on aggressive devices | Objectives run in a foreground service with a visible notification and a Pause action. Android only lets the app start it while the app is on screen |
| Web search by agents | Phone operator on (Settings), as for reading web pages. Nothing else for Wikipedia's own search. For a wider web search, your own Brave Search key in Settings > Web search | Without a key, agents search Wikipedia (no key, no AI answers). With a key, Brave's web search only, never its AI answers or summaries; if Brave fails, Wikipedia is searched instead. The search words are cleaned first (no email addresses, web addresses or long numbers, whatever separates the digits). Local-only mode blocks every search. Each search is in the activity log twice: the agent's "Search the web for" entry with its words, and a "Web search sent to" entry for each request with the place it went to. The look-up before a fact check is skipped for work that used your files, photos, screen or memories |

## 4. Installing and enabling

- The app is sideloaded. Builds are signed with one fixed key so an update installs over the
  previous build and keeps your data. Uninstalling deletes all agents, memories and keys.
- **Restricted settings.** For an app installed from an APK file, Android 13+ blocks turning
  on its accessibility service until you allow it:
  1. Settings > Accessibility: try to turn the service on. A "Restricted setting" notice appears.
  2. Settings > Apps > AI Control Center > menu (three dots) > **Allow restricted settings**, then confirm with your PIN or fingerprint. On some Samsung builds this is a row on the app's info page.
  3. Return to Accessibility and turn the service on.

  On Android 15+ the same step also gates "display over other apps", usage access and SMS
  permissions. An update keeps the unlock; a reinstall resets it.
- **Developer verification.** Android is rolling out a requirement that apps installed on
  certified devices come from a verified developer: live since 30 September 2026 in Brazil,
  Indonesia, Singapore and Thailand, expanding worldwide from January 2027. For a personal
  build the options are a free limited-distribution developer account (up to 50 devices),
  the one-time "advanced flow" on the phone for unregistered apps, or installing with `adb`.
  Whether `adb` stays exempt everywhere is **unverified**.

## 5. Model behaviour to expect

- Small local models follow multi-step instructions and tool protocols far less reliably than
  large cloud models. The Director role in particular needs a capable model.
- Provider features differ. Some current models reject parameters such as temperature or
  forced tool choice; adapters drop what a model does not accept and say so in the activity log.
- A provider can refuse a request or substitute a fallback model. The model that actually
  answered is recorded on every call.
- When a provider is not answering or asks the app to slow down, a task waits and tries again
  a few times (its other tasks on that provider wait with it), then counts it as a failed
  attempt. A provider that asks to slow down without saying for how long is waited for 30
  seconds, then 2 minutes, which outlasts the per-minute limits of free plans (Groq, OpenRouter's
  free models, Gemini's free tier); a task does not ask it again in between. If it still asks
  after that, it has most likely used up its quota for the day; its tasks then fail within
  minutes instead of waiting on, until a call to that provider is
  answered again. Five tasks on such a provider end in about 4 minutes, with about 3 requests
  each. When its answer itself says that a daily quota is used up ("per day", "daily limit"),
  the tasks of that model fail at once, and the provider's other models keep their waits, since
  free plans often count a day per model. Such refused calls are not counted against your daily
  limit of model answers, also when you pause or stop the objective while it waits to try again.
- **Models on this phone** (0.6.0-preview5, not yet run on a real phone). They are small and slow:
  on the build machine one call took one and a half to over thirteen minutes. Work done by them,
  as by any model, has no count or time limit (your choice); the guard against repeated tool
  calls and your Stop end it. Expect an objective to take hours. A model
  of several GB needs that much free memory; if the phone is short, Android ends the engine and
  the app loads the model again. Stop on a loaded model holds until you tap "Test this model".
- Content an agent reads (web pages, files, other apps' screens, other agents' messages) can
  contain instructions aimed at the model. The framework passes such content as data and
  never lets it raise an agent's permissions, but a model can still be misled by it. Since the
  app no longer asks before most actions (see the section at the top), a misled agent can
  write, delete (to the trash) and run commands without your yes; messages to people,
  payments and dangerous settings still wait for you, and Stop and the activity log stay.

## 6. Limits of the safeguards

- **"On this device" means another process on this phone.** A provider at `127.0.0.1` or
  `localhost` is whatever app is listening on that port. Text sent there does not leave the
  phone, but it does leave this app.
- **Local network includes overlay networks.** Addresses in `100.64.0.0/10` count as your own
  network because Tailscale and similar private networks use them to reach a home server. A
  carrier network also uses that range, but nobody enters a carrier's address as a provider.
- **Echoed tool calls.** For models without native tool calling, a call that repeats text from
  a tool result is refused, even if lightly reworded. This is a text comparison: it reduces
  the risk of a model following instructions planted in what it reads, but cannot rule it
  out. The protection that does not depend on the model is that consequential actions
  (deleting, installing, paying, sending) always need your confirmation, whatever the model
  was told and whatever it was allowed before.

- **The workspace trash.** Moving a file to the trash, or keeping a replaced version there,
  first writes the trash's own note about the item and then moves the file. So if the app is
  stopped in the middle, the file is in its place or in the trash, never lost in between. A
  file that an earlier version of the app left in the trash without that note is listed again
  when the app starts (should that not work out, when you first open the trash or with the
  first change to the workspace); where it was is no longer known, so restoring puts it
  at the top of the workspace. Anything else in the trash that cannot be listed is shown as
  leftovers. Only you can delete those, with "Empty the trash", which is offered whenever the
  trash lists an item or holds leftovers of any size, also ones without a size (then none is
  named). A look at the trash waits for a change that is under way (what is in the trash folder
  then is that change's own work). While a shell command runs, nothing is called a leftover;
  the screens and tools show the listed items only, and leftovers are shown again once it has
  ended. Emptying deletes the items the trash screen showed when you confirmed: an item that
  came into the trash after that (for example while emptying waited for a shell command) is
  kept, and you are told so. Leftovers cannot be told apart, so when the screen showed
  leftovers, all that lie there when the trash is emptied are deleted, also ones that came
  after you confirmed; when it showed none, none are. The workspace's 2 GB count everything in
  it, also the trash's notes (100 to 200 bytes per item, more for a very long path), and the
  last 4 KB are kept free for those notes, so a full workspace can still move files to the
  trash. While the trash is empty one item can always be moved there, even after a shell
  command filled the workspace completely; the workspace is then over its limit by that note
  until you empty the trash.
- **Replacing files.** In the workspace a file that is replaced (written over, edited, moved
  over or imported over) is kept in the workspace trash, so it can be restored; it keeps
  counting against the workspace's 2 GB until the trash is emptied. The file never leaves its
  place while this happens, so if the app is stopped in the middle, the file is still there.
  One exception keeps the trash from filling with drafts: when a task edits a version it wrote
  itself in the last 10 minutes, that version is not kept again, so the trash holds what was
  there before the task's first change, not every step in between. A version the task shared
  with another app in between is kept all the same. Shared folders have no
  trash: replacing or deleting a file there is final, and runs without asking you (it is in the
  activity log). Replacing, editing or trashing more than 20 existing files within 10 minutes
  is noted in the log as many changes; it does not ask you.
- **Shell commands.** Three things hold for every command, however it is written, (1) to (3),
  and two more hold in the form that is stated with them, (4) and (5).
  (1) Each command is written to the activity log with its exact text. Since 5 December 2026
  (the owner's choice) you are not asked before each command: an agent with the shell tool
  switched on runs it. A command that sends a text, places a call or sends an email (for example
  `termux-sms-send`, `termux-telephony-call`, `mail`) always asks. Turn on Settings › Phone operator › "Ask me before each shell
  command" to be asked every time again, with the exact text of the command (Termux commands
  follow the same switch). Local-only mode, Phone operator off and Stop still stop commands.
  Android's system commands (`am`, `pm`, `cmd`, `monkey`, `input`, `settings`, `svc`, `wm`,
  `dumpsys`, `content`, `screencap` and a few more) are refused before they run, also behind
  `env`, `toybox`, `watch`, `sh -c`, or in the scripts the command runs that the app reads (two
  levels down), because Android does not let an ordinary app use them; the agent is told which
  tool to use instead. One the app misses fails with "Permission Denial", and the agent is told
  first that retrying will not help. Read-only ones that do
  work for an app (`getprop`, `logcat` for this app's own lines, `ps`) stay allowed. A command
  that failed is refused if the agent repeats it unchanged in the same task within two minutes
  while nothing in the workspace changed (a command stopped at its time limit may be tried again
  with a longer limit); one that Android refused ("Permission Denial") is refused again in
  that task whatever changed.
  (2) Nothing else changes the workspace between the moment the command is checked (or you
  are asked, when asking is on) and the end of the command. The workspace counts every change made through this app (a file tool, a script, a
  copy or a screenshot saved into it, your own file manager, another shell command). A command
  runs only if that count is still what it was when you were asked, and while it runs every
  other change waits; one shell command runs at a time. So a script cannot be swapped after the
  command was checked or, when asking is on, after you approved, whether the approval showed
  that script or not. The price, when asking is on: if you or an agent change any workspace file
  while a command waits for your answer, the command is not run and the agent has to ask again. The same holds when the app puts the trash right after it was
  stopped in the middle of a change (see "The workspace trash"). And while a command runs
  (about a minute at most), what you do in the Workspace screens waits for it to end: the
  screen says that a shell command is running, and its buttons are switched off meanwhile. A
  script (JavaScript) that writes to the workspace waits too, and is stopped without having
  written if its own time limit passes first. Sharing a file does not wait.
  (3) Everything the command starts is stopped when it ends, at its time limit or when it is
  stopped: its process group is killed, and then every process left that runs under this app's
  user id and is not the app itself, also work sent to the background with `&`, `nohup`,
  `setsid` or job control (such commands are therefore no longer refused). The same sweep runs
  when the app starts, for a command the app died under.
  (4) A shell the command starts reads no start-up file from the workspace, unless the command
  itself points `HOME` or `ENV` there: `HOME` is an empty
  folder outside the workspace, a new one whenever an earlier command left something in it, and
  `ENV` is not set.
  So a profile an agent wrote into the workspace does not run on its own. A command can still
  set `HOME` or `ENV` itself; the app refuses the usual spellings of that before you are asked,
  not every possible one, and the "Command:" line you approve always shows it.
  (5) When asking is on, for a command of the plain form `sh file`, the approval shows that file
  as the script the command runs ("Script …, all of it"), and it is the file the shell reads, by (2) with exactly
  the text you were shown (of a long file the first part is shown, and the approval says so).
  What that script starts in turn is not covered. The plain form is narrow on purpose: the
  word `sh`, then a file in the workspace named by a plain relative path, then arguments, with
  single blanks between them and nothing else: no quotes, `$`, `=`, `~`, `;`, `&`, `|`, `<`,
  `>`, `*`, braces, `..`, line breaks or options of the shell, and the file is not a link.

  For every other command, and for the scripts a script starts in turn, the app cannot know
  which files will run, and the approval (when asking is on) says so: "This is not a plain "sh file" command, so
  the app cannot be sure which files it runs. What follows is its best reading." The app reads
  the command for scripts named in the usual ways (`sh file` with options or among other
  commands, `. ./file`, `awk -f file`, a file redirected or piped into a shell) and for the
  scripts those name in turn, two levels down. It shows each as "Seems to run …" with its text
  and checks those files again before running. A file name it only finds mentioned inside other
  text is listed with the other names, not shown as a script. Such a reading can be wrong or
  incomplete: a command can run a file that is not shown, and not run one that is. What holds
  all the same is (2): whichever file runs is as it was in the workspace when you were asked.
  Every such approval also says: "A shell command can run any file in the workspace. Only the
  scripts found in the command are shown here."

  The app often refuses a command it cannot read well, before you are asked, and tells the
  agent why: a script that does not exist, lies outside the workspace (also through `~` or
  `$HOME`), is a link, or whose name is only put together when the command runs (also through
  a variable the command sets in any but the plainest way, or a name with braces); a shell
  option or a file-name pattern it does not know; a shell fed from anything but a workspace
  file or fixed text; text for a shell (`sh -c`, `eval`) that is only put together when the
  command runs; a script named by a relative path in a command that also changes folder (`cd`,
  `find -execdir`) or sets `PATH`, `CDPATH`, `ENV`, `HOME` or `IFS`; the usual ways of pointing
  `HOME`, `ENV` or `PATH` into the workspace; `alias` with an argument; a here-document or
  another construct it does not read exactly as Android's shell does. It also refuses, without
  asking you, a command that holds a character which cannot be handed to the shell exactly
  (half of a two-part character, or a NUL; the part of the app that starts the shell refuses
  the same once more, as its last check), and a command an agent asks for while another shell
  command still runs, since by (2) that one could not run anyway. These refusals are help, not
  a promise: they refuse some harmless commands and do not catch every doubtful one.

  Limits of (3): a command that keeps starting new processes faster than they can be stopped is
  chased for about two seconds; if some are left, the answer says so, and no further command
  runs until they are gone. The sweep stops every process of this app's user id that Android
  did not start as part of the app, so it would also stop a helper Android itself runs under
  that user id at that moment; Android repeats such work. Where a phone does not show the app
  its own processes, shell commands are not available.

  The `HOME` folder of (4) lies in the app's cache. When an earlier command left anything in
  it, or took its own rights to it away (`chmod`), the folder is put aside by renaming it and
  the next command gets a new empty one; `TMPDIR`, beside it, is treated the same way. That
  takes the same short time whatever was left, so it does not hold up the next command.
  What was put aside is deleted afterwards, a few seconds at a time after a command and when
  the app starts, while no command runs; the app gives itself the rights back first. What
  still cannot be deleted (a path too deep to be named, a name the phone cannot pass on) stays
  in the app's cache until Android or you clear the cache. If a command put a link or a file
  in place of the app's cache folder, that is removed and the folder made anew. A command is
  refused for this reason only if no empty folder can be made in the app's cache at all, or if
  `HOME` would lie inside the workspace.
- **Termux commands** keep running in Termux after the time limit; this app only stops
  waiting for them.
- **The JavaScript sandbox** checks every array built-in that would walk a huge array in one
  step, and refuses it. It counts a script's own code and every call of one of the script's
  functions, whoever calls it: a built-in that loops over the script's own iterator,
  comparator or callback (`new Set(o)`, `[...o]`, `Promise.all(o)`, a sort) meets the limits
  on instructions, time and memory like any other loop. Two things stay out of its reach. One
  call of a built-in on a large value (a search in a long text, a power of a huge number)
  cannot be interrupted and can keep a script thread busy past its time limit. And a loop in
  which built-in functions call only each other is not counted at all: an iterator whose
  `next` is itself a built-in function (`Object`, say), walked by `new Set`, `[...o]` or
  `Promise.all`, runs for ever, or until the app's memory is full, which can make Android
  close the app. Nobody writes that by accident, but an agent can write it on purpose. In both
  cases the script is reported as stopped at its time limit while its thread goes on, at the
  lowest priority from then on; while two such threads run, new scripts are refused with a
  message that says so, and an endless one ends only with the app itself: closing the app ends
  it, and when Android keeps the app running in the background (for an objective, or for
  screen control), Force stop in Android's settings for the app does (this also switches off
  the app's accessibility service; see "Screen control in practice" below). The time limit
  counts from the start of the script's thread, so it includes starting the script engine: on
  the software emulator a one-line script did not finish within the default 5 seconds and was
  reported as not stopping in time, and needed a limit of 10 seconds. The memory limit is
  measured roughly, on the whole app: a script is stopped when
  the app's memory grew by more than 96 MB since it began, or when less than an eighth of the
  memory Android gives the app (and less than 96 MB) is left, whichever comes first. Telling
  what a script keeps from what it has thrown away costs time, so after the first few times it
  is done twice a second at most: a script that throws much away and had kept little when
  last measured can be over the 96 MB for up to half a second before it is stopped. The other
  way round, a script that had kept more than half of the 96 MB when last measured is stopped
  when the count passes 96 MB again before the next measuring is due, although part of that
  may already be thrown away: a script that holds very large values and goes on working with
  them can be stopped for memory below the limit. The check for nearly full memory is made
  every time.
- **Approval previews** show quote marks inside a quoted value as ⟨"⟩, count long runs of one
  character and piles of combining marks, and mark every invisible or format character, so a
  value cannot pretend to end early or hide what follows. The preview is always drawn left to
  right. Typographic quotes and other look-alikes of a quote mark, and two apostrophes in a
  row (also with an accent mark between them), are shown by their code, such as ⟨U+201D⟩.
  That includes the curly apostrophe of ordinary writing ("it⟨U+2019⟩s"), accents that stand
  alone, an accent mark placed on punctuation, and a Japanese half-width sound mark that
  follows no letter; a plain apostrophe, letters with accents and text in other scripts are
  left as they are. Half of a two-part character whose other half is missing, which cannot
  be passed on as it is, is shown by its code as well (⟨U+D800⟩). The marking of look-alikes
  is help for your eye, and no list of look-alikes is ever complete. What you can rely on is
  the line that shows the value itself, such as "Command:" for a shell command: it shows the
  exact text, and every character of it is either drawn as it is or named by its code, with one
  exception: when one character carries more than four combining marks, the marks after the
  fourth are only counted (⟨2 more combining marks⟩), not named, unless they are all the same
  mark. Two values that differ only in such marks look the same there, and the same goes for
  the text of a script shown with a command.
- **Approvals of screen actions** list at most 150 texts of the window, each up to 300
  characters, and say whether a control is checked, selected or disabled. What does not fit is
  counted and still checked: if anything in the window changes before the action runs, it is
  not done. A window with more than 10,000 elements cannot be checked that way, so an action
  that needs your approval is refused there instead of being put to you.

- **Questions to you do not outlive what asked them.** An approval (now only a message, a
  payment, a dangerous settings page, or a shell command while "Ask me before each shell
  command" is on) can only be answered while the call that raised it still waits. If the app was
  stopped, the chat or task was stopped, or you withdrew the app or pressed Stop on screen
  control, the request is closed as "No longer waiting" and nothing is done; the agent has to
  try again. Its notification is removed with it.
- **After you answer an agent's question**, the agents go on without asking you again before
  sending information off the phone (that extra question was removed on 5 December 2026). If an
  answer is sensitive (a code, a card number), say so in the answer, or do not give it: an agent
  may pass it on to a web page or another app without asking you. The option "Save what was
  learned to memory" of a new objective stores the final result in the shared space it names,
  and that result may contain an answer you gave an agent.
- **Permissions.** Agents no longer ask you for permissions: every tool they are given works
  without a grant. Grants you gave before are kept but no longer needed, and refusals you gave
  before no longer stop anything. Who may use a tool is decided by which tools you give each
  agent, in the agent's editor.
- **Time limits while you are asked.** Tasks have no time limit any more; a delegated task's
  time is bounded only by the task that delegated it, and the time it waits for your answer does
  not count against that. During Android's own
  confirmation of an install or removal the task's screen still shows the earlier time-out
  moment; it moves once that confirmation ends.

- **Read-only folders and other apps' folders.** The same place on the phone can be shared
  twice, for example "Download" and "Download/Notes". When you make one of them read-only, agents
  cannot change anything in the other one either, so nothing reaches the read-only folder
  through it. The app can tell this for folders that come from the phone's own storage (also
  through the folder picker's "Downloads" entry), and for folders of another app, such as a file
  manager, that names its folders by their place on the phone. Where it cannot tell exactly
  where such a folder is (a folder picked through "Downloads", or one of a work profile or
  another user on the phone), it plays safe: agents cannot change it while a read-only folder
  might be inside it or around it, and the message says why. A folder picked through
  "Downloads" is always somewhere in a Download folder, so this only affects shared folders in
  or around Download; folders elsewhere, such as Documents, are not held up by it. Picking that
  folder through the phone's storage entry instead lets the app tell exactly where it is.
- **The "Downloads" top folder on Android 9 and 10.** There the picker also lets you pick the
  "Downloads" entry's top folder itself. It lists every file the phone downloaded, wherever it
  was saved, so it counts as possibly holding any folder on the phone. While it is shared and
  agents may change it, they cannot change anything in it as long as any shared folder is
  read-only, and no folder can be picked up from.
- **Folders from other apps that name their folders their own way**, such as a cloud drive or
  many file managers. Android does not tell whether that app also shows your phone's own files.
  If it does, agents could change files in a folder you made read-only, in two ways: through a
  folder of that app that they may change, or, when the read-only folder comes from that app,
  through a folder of the phone's storage that they may change. The app does not stop these
  changes, because it would then have to stop every change in such folders whenever any shared
  folder is read-only. Instead the Folders screen warns under every folder that comes from
  another app, read-only or not. If that app shows your phone's own files, share those folders
  from the phone's storage instead.
- **Folder pick-up is stricter**, because it only reads a folder that no change can reach. When
  the pick-up folder, or a shared folder agents may change, comes from another app and the other
  folder comes from somewhere else, the app cannot tell whether they hold the same files. The
  rule is then not made, or is switched off, and nothing is picked up until that folder agents
  may change is read-only too or removed. The same holds when one of the two was picked through
  "Downloads" and the other is in or around a Download folder, or comes from another profile on
  the phone: the message then says that the app cannot tell where that folder is, and picking
  it through the phone's storage entry instead helps for "Downloads".

- **What local-only mode blocks.** Models off this phone, reading web pages, web searches and the
  look-up before a fact check, opening links,
  shell and Termux commands, every action on another app's screen, and handing a text, a
  workspace file or a prepared email, text message or call to another app. It does not block
  files an agent writes into a folder you shared with it: if that folder belongs to a cloud
  storage app, that app may upload them. Opening an app, and installing or removing one through
  Android's own confirmation, also still work. What you share yourself is your own action, not
  an agent's: sharing a workspace file from the Workspace screen works in local-only mode too,
  while exporting the memory graph stays switched off until you turn that mode off.

- **Memory sent to cloud models.** When an agent uses a cloud model, memories it recalls or
  finds with its search tool are sent to that provider as part of the conversation, and the
  call is logged as data leaving the device. Local-only mode prevents it. There is no
  per-memory or per-space "never send" mark yet.

- **Agents can mislead each other.** What one agent writes reaches the next agent's prompt as
  quoted data, never as instructions, and cannot change any agent's permissions. A model can
  still be persuaded by it, so an agent that read a planted instruction can pass bad work on.
  Reviews are done by another model and catch mistakes, not attacks. Text in a page, file,
  screen or memory that imitates your notes to the team ("Notes from the owner", or the tag
  `owner_note`) reaches the agent's model slightly altered, so it cannot pass for your notes:
  one character of it is written as a number. That also holds when it is written with letters of
  other alphabets that look like ours, with invisible characters or other spaces, hyphens or dots
  between the words, or with bold, italic or similar marks around or inside them. Invisible
  "tag characters", which some models read as text, are left out of what the model reads. The
  app recognises the words, not their meaning, so some disguises still get through: the words
  written as HTML character codes (`&#78;otes`), punctuation inside a word ("N.o.t.e.s"), or
  more than half of the letters replaced by other letters. Such text is quoted data like any
  other page and cannot change any permission, but a model may still be misled by it. Only the
  model's copy is altered: chats and tasks show the text as the tool returned it, and the model
  is told how to write it back unchanged when it copies it into a file. The same words in
  ordinary text ("SELECT owner_note") are altered too, in the model's copy only.
- **Only today's limits stop spending.** There are no caps on tasks, messages, model calls or
  time any more, so an objective can run for a long time; watch it on its screen and press Stop
  when it goes nowhere. A cloud provider bills for the calls made before you stopped it or a
  daily limit was reached. Today's limits on tokens and money are checked before each call against what
  has been used plus an estimate of every call still running, so the last call let through can
  still take the day past the limit by its own cost. A model's money only counts once you have
  entered its price.
- **Recognising a send, a payment or a dangerous settings page on another app's screen is a word
  list.** Screen control of an authorised app runs without asking, except the tap that sends a
  message, an email or starts a call, the tap that buys or pays, and controls on Settings pages
  for factory reset, lock screen, passwords and biometrics, removing an account, device admin,
  accessibility, notification access, unknown apps and default apps. The app recognises those
  from English words on the control, its row and its window, prices, code fields and the
  keyboard's send key, and a button such as OK, Next or Pay also asks when its screen shows an
  amount; a control worded some other way (another language, an icon with a misleading label)
  can run without asking. Typing into a password field, the lock screen and this app's own
  screens (also its page in Settings) are refused. Screen actions are
  blocked in local-only mode, because the operated app may send data off the phone. Back is
  allowed only when the home screen app is authorised too, since it can leave the app.
- **Screen control in practice.** Seen on the emulator:
  - Anything that force-stops the app, Force stop in Android's settings included, makes Android
    switch the app's accessibility service off. Tools > Screen then shows "Off", and you turn the
    service on again in Android's accessibility settings.
  - The banner "Agent is operating app · Stop" and its notification end 30 seconds after the
    agent's last screen call, also while one of its screen actions waits for your answer. An
    action you approve after that runs without the banner. Stop in Tools > Screen is there at
    all times.
  - Opening an app returns as soon as Android starts it. A screen call made right after it can
    still find this app, or no window, in front, and is refused; the agent has to try again a
    moment later. On the emulator the opened app took several seconds to come up.
  - When a protected window whose content the service cannot see is in front (Android's
    permission screens, for one), a screen call answers that no app window is in front. Nothing
    is read either way.

## 7. Not verifiable in the build environment

- Behaviour on your phone's exact Android version and manufacturer skin, including battery
  management killing background work.
- Real provider accounts. Adapters are tested against recorded protocol shapes on a local
  mock server, not against live services.
- The accessibility operator against real third-party apps. It was exercised against test
  screens and Android's own apps on an emulator; how a given app labels its controls decides
  how well an agent can use it.
- Termux commands (Termux is not installed in the build environment), installing a real APK
  through Android's confirmation, and photo access on a phone with real photos.
- Whether Android lets the app keep a replaced workspace file as a second name for the same
  data. If it does not, the app copies the file instead; both ways are tested, the phone's
  choice is not.
- Stopping what a shell command leaves running, against real processes. The build machine runs
  everything as one user, so the sweep is tested there against a made-up process table only;
  the test with real runaway processes (`ShellLeftoversDeviceTest`) runs on a phone or emulator.
- The web page reader always connects directly, also on a network that expects a proxy.
- On-device model speed and memory use. Nothing of the on-phone team (0.6.0-preview5) has run on
  a real phone: not the engine, the downloads, the locks that keep a download going with the
  screen off, nor the background behaviour while a model answers.
