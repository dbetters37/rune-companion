# Status

What is built, how it was checked, and what is not there yet. Updated at the end of each phase.

## Phase 1: core application, registry, agent creation (complete)

### What works

- **App shell.** Eight sections (Dashboard, Agents, Models, Tasks, Memory, Tools, Activity,
  Settings); bottom bar plus "More" on phones, navigation rail on wide screens; dark and light
  themes following the system.
- **Agents.** A starter team (Director, Researcher, Analyst, Writer, Reviewer, Operator) is
  created on first start. Create from templates or blank, edit every field with validation
  next to the field, duplicate, enable or disable, designate the Director, delete (the
  designated Director is protected). Each agent shows whether it can run and exactly why not.
- **AI applications.** Scan the phone for installed AI apps (a catalog of 57 known packages,
  apps that answer the assistant intent, and a cautious name match shown as "Unverified" until
  you confirm it); register any installed app by hand; see what each app exposes and what the
  framework is permitted to do with it; open an app or hand text to it; enable, annotate,
  remove. A removed app stays removed across scans. An app that is uninstalled, reinstalled
  or re-signed loses its accessibility authorisation.
- **Registry directory.** One live view of agents, apps, providers and models feeds the
  dashboard: counts, the Director's state, a "Needs attention" list that links to the fix, and
  an interactive agent network (zoom, pan, tap a node).
- **Activity log.** Every registry change and hand-off is recorded; filter by type, severity
  and "information left the device"; open an event to see all fields.
- **Settings.** Local-only mode, activity retention, orchestration limits (stored now, used
  from Phase 4), a device report (chip, memory, storage, platform features, guidance on which
  local models are realistic).
- **Storage and security.** Room database encrypted with SQLCipher; its key is random and
  sealed by a hardware-backed Android keystore key. A keystore-backed vault for API keys is in
  place for Phase 2. Cloud backup is disabled. The APK is not debuggable.

### What is deliberately not there yet

- No model providers or models can be connected, so no agent can run. The app says so once on
  the dashboard. This is Phase 2.
- Tasks, Memory and Tools each show one screen stating that the section is not built yet.
- Accessibility operation can be authorised per app, but nothing uses it until the operator
  service exists (Phase 5); the app says so in the warning dialog.

### How it was verified

| Check | Result |
|---|---|
| Unit and UI tests, all modules (`./gradlew test`) | 481 pass: core, test kit and framework 82; data 202; device 85; app 112 |
| Contract suites | The in-memory and the Room implementations of every storage port pass the same suites, including re-emission, concurrent updates and hostile content |
| Screenshot tests | 59 screens and states rendered; reviewed by eye for layout, truncation and contrast |
| Independent reviews | The foundation and the data layer were each reviewed by a separate reviewer; findings were fixed (see below) |
| Android 14 emulator (software emulation) | Release APK installs and starts; the dashboard renders; the starter team is stored; the database file on disk is not readable as SQLite (encrypted) |
| Instrumented tests on the emulator | 16 pass against the real Android keystore and SQLCipher: key creation and reuse, non-exportable AES-256-GCM key, tamper detection, a lost key is reported and never silently replaced, the database reopens with its data, a wrong key fails |

Defects the reviews found and that are now fixed and covered by tests:

- A crafted provider address could be classified as "on device" although an HTTP client would
  send it to a remote host. Addresses are now parsed strictly and anything unusual counts as
  cloud.
- An app replaced under the same package name kept its accessibility authorisation.
- A removed app reappeared at the next scan.
- The vault could delete its key after a transient keystore error, and could treat an
  unreadable vault file as empty and overwrite it. Both would have lost every stored secret.
- One unreadable settings field reset all settings, including turning local-only mode off.

### Not verified

- Nothing has run on a physical phone. Start-up was checked only on the emulator's Android 14
  image, which has no Google apps and no AI apps installed, so the device scan found nothing
  there; scan logic is covered by Robolectric tests with simulated packages.
- Package visibility on a real device (whether every catalog app is actually seen).
- Most catalog package ids come from store listings and were not confirmed on a device.
- Android versions other than 14 (emulator) and 15 (Robolectric runtime).

### Known rough edges

- On the Agents list the "New agent" button covers the last visible card until you scroll.
- The activity screen shows the newest 300 matching events, without paging or text search.
- All text is English and hard-coded.
- The signing key in `keystore/` is public (see README).
- If the database key is ever lost, the only recovery is clearing the app's data; there is no
  in-app reset flow yet.

## Phase 2: model providers and agent execution (complete)

### What works

- **Providers.** Add a provider from presets: OpenAI, Anthropic, Google Gemini, OpenRouter,
  Groq, Mistral, DeepSeek, xAI, Ollama on this phone or on your network, LM Studio, llama.cpp
  server, any OpenAI-compatible server, and the built-in simulator. Each shows where text sent
  to it goes (on this device, local network, or cloud), its connection status, and whether a
  key is stored. Check the connection, refresh the model list, edit, disable, remove. "Find
  servers on this phone" looks for local model servers.
- **Keys.** Entered once in a masked field and stored in the keystore-backed vault. They are
  never shown again, never logged, and only ever sent to the address they were entered for:
  changing the scheme, host, port or kind of a provider requires entering the key again.
- **Models.** Listed from each provider, grouped by provider, with capabilities (tool calling,
  vision, reasoning and coding tiers, context window) marked as reported or estimated. Edit,
  disable, add by name, remove.
- **Agents run.** Assign a model (and fallbacks) to each agent, switch its tools on or off,
  and chat with it. Replies stream; tool calls appear as their own rows with their results;
  a turn keeps running if you leave the screen and can be stopped. Every reply says which
  model answered and how many tokens it used. Above the input, the chat always says where your
  text goes.
- **Tools.** Two read-only tools so far: the current date and time, and the list of agents.
  Models without native tool calling use a prompted protocol.
- **Simulator.** "Try with the simulator" lets you exercise chat, tools and the activity log
  with no key and no network. Every simulated reply says it is simulated.
- **Privacy controls with real effect.** Local-only mode blocks every provider and tool that
  is not on this device, immediately, including retries already in progress. Every model
  call, connection check and model listing that leaves the device is logged with where it went.
- **Dashboard.** Providers online and with problems, agents working right now and on what,
  working agents highlighted in the network, provider problems in "Needs attention".

### How it was verified

| Check | Result |
|---|---|
| Unit and UI tests, all modules | 1,023 pass: core 11, test kit 44, framework 191, providers 202, Claude adapter 89, data 228, device 85, app 173 |
| Provider adapters | Request and response formats, streaming, tool calls, errors, model listing and health tested against a local mock server for each adapter |
| Database upgrade | 0.1.0 installed and used on an Android 14 emulator, then 0.2.0 installed over it: the agents, the designated Director and the settings were kept; the encrypted database migrated from version 1 to 2 |
| On the emulator | Simulator assigned to all agents, a chat turn completed end to end through the encrypted database; the starter agents received their tools during the upgrade |
| Independent review | An adversarial review of the engine and adapters found 11 problems, 2 of them critical. Three rounds of fixes followed, each checked by a separate verifier who re-ran the reviewer's reproductions and tried to get around the fix |
| Screenshot tests | Every new screen in dark and light, a wide layout, and a 360 dp narrow phone |

What the review found and what was fixed:

- The Claude adapter followed HTTP redirects, so a local proxy or another app on the phone
  could forward conversations to an internet server without any check or log entry. Redirects
  are now refused for every provider.
- Retries re-sent a prompt without re-checking local-only mode, the provider's state or its
  key. Every attempt is now checked again, and the network library's own silent re-sends are
  switched off, so one model call is never sent more times than the log says.
- Changing a provider's address kept its key, which would then go to the new address. The
  key must now be entered again; keys are stored under a new name on every change, so a
  failed save can never pair the new key with the old address.
- Text a model reads (for example a tool result) could make a small model issue a tool call
  by repeating it. Such echoed calls are refused, including when the model alters the text
  slightly while copying it.
- Health checks and model listings to cloud providers were not logged. They are now.
- Smaller fixes: a malformed tool call is answered with an error the model can act on
  instead of ending the turn; tool permissions reflect the agent's current settings mid-turn;
  local server names that resolve to public addresses are refused; system proxies are never
  used for local servers; live reply text stays fluid for very long replies.

### Not verified

- **No real provider was contacted.** All adapters were tested against recorded request and
  response formats on a mock server. The official documentation for OpenAI, OpenRouter and
  Gemini could not be reached from the build environment, so those formats rest on
  documentation knowledge rather than a fresh reading. The first real use of each provider is
  its first live test.
- Nothing has run on a physical phone.
- Code shrinking is off, so the APK is about 80 MB, mostly the Anthropic SDK's libraries.
  Shrinking needs to be proven on a device first.

### Known rough edges

- "Find servers on this phone" only looks on this phone, not on your network.
- After a provider fails a check, its agents stay blocked until it is checked again (on start,
  when the app returns after 10 minutes, or with "Check now").
- The flag "answered by another model" compares model names, so a provider that answers under
  an unrelated alias of the same model is flagged.
- Conversations are not paged; very long conversations with many images load slowly.

## Phase 3: individual and shared memory (complete)

### What works

- **Private memory per agent.** Each agent has its own memory, which no other agent can read.
  Switch it off per agent in the agent editor.
- **Shared knowledge spaces.** Create spaces and allow each agent to read and, separately, to
  write each one. The starter space "Team knowledge" is readable by the starter agents and
  writable only by the Director. Agents are never given access to a space you did not allow.
- **Short-term task memory** that expires (3 days by default), with the important parts kept
  long-term when a task ends (used by the Director in Phase 4).
- **Agents use memory.** Agents can search, save and share memories with tools, and recall
  relevant memories automatically before replying (switchable per agent, with a limit).
- **Semantic search, offline.** Search ranks by meaning, keywords, recency and importance. It
  runs on the phone with no download and no network.
- **Provenance.** Every memory says who wrote it, in which chat or task, with which model and
  when, what it was derived from, and every later edit, share and promotion.
- **Links and graph.** Link memories (relates to, supports, contradicts, derived from, part
  of, references, replaces). The Graph tab draws them interactively, coloured by agent and
  space, and exports the graph as `aicc.memory-graph` JSON through the share sheet, for an
  external graph viewer.
- **Memory section**: an explorer with search and filters, memory details, a new-memory form,
  spaces with per-agent read and write switches, and the graph.

### How it was verified

| Check | Result |
|---|---|
| Unit and UI tests, all modules | 1,303 pass: core 11, test kit 57, framework 240, memory 107, providers 202, Claude adapter 89, data 272, device 85, app 240. The app suite passed three times in a row |
| Storage | The Room implementation and the reference implementation pass the same memory contract suite; migrations 1 → 2 → 3 and 2 → 3 tested with data in every table |
| Upgrade on the emulator | 0.3.0 installed over 0.2.0: agents, models and conversations kept; the "Team knowledge" space created with the intended access |
| On the emulator | A memory created, stored in the encrypted database, found by search, and drawn in the graph |
| Independent review | An adversarial review of the engine, storage and agent integration found 11 problems (1 critical). Two rounds of fixes followed, each checked by a separate verifier who re-ran the reviewer's reproductions |

What the review found and what was fixed:

- Recalled memories were placed in the system prompt, where a stored note could pose as an
  instruction. They now travel as a quoted data block with a per-turn marker; nothing inside
  a memory can start a line of the frame or close it.
- Memory text that had appeared in a chat kept being sent to the model after the memory was
  deleted or access to it was revoked. Chats now store references and re-check access on
  every read.
- Sharing or promoting a memory overwrote who originally wrote it, and edits were not
  recorded. The original provenance is now kept, with an append-only history.
- Deletes could race with updates and shares and bring a memory back. Writes are serialised,
  and a copy and its link are stored together or not at all.
- With large stores, recall and agent deletion read far too much (including other agents'
  short-term memory), and recall could not be interrupted. Reads are now bounded and
  interruptible; in the reviewer's test a slow recall went from 1.6 s to 0.2-0.3 s.
- Smaller fixes: switching on local-only mode stops a maintenance pass at once; deleted
  agents' memory is cleaned up even after an interrupted deletion; search folds accents; a
  memory and its shared copy no longer take two recall slots; re-sharing never overwrites
  edits someone made to the shared copy.

### Not verified

- Search quality with real-world memories at scale. The offline embedder recognises
  inflections and shared word parts, but it is not a language model: it finds related wording,
  not related meaning in different words, and a single misspelt word may not be found.
- Performance with tens of thousands of memories on a phone. Bounds and timings were measured
  on a desktop JVM.
- Nothing has run on a physical phone.

### Known rough edges

- Counts on the Memory screens load the full memory list; very large stores will load slowly.
- Memory upkeep (deleting expired short-term memory) runs at start and every 30 minutes while
  the app is open, not in the background.
- Exporting the graph is refused while local-only mode is on, even when you would only save
  the file on the phone.
- Deleting a space while editing an agent's memory settings at the same moment can lose one of
  the two changes.

## Phase 4: the Director and multi-agent work (complete)

### What works

- **Objectives.** In Tasks, give the Director an objective. Choose whether results are
  reviewed and whether what was learned is saved to a shared space (only offered when the
  Director may write one, which the form names). Before you start, the form says which models
  the team will use, whether any of them is off the phone, and which agents cannot run.
- **The Director's nine steps.** It interprets the objective, writes a plan of tasks with
  completion criteria and dependencies, picks an agent for each task by skills, current load
  and reliability (never an agent that cannot run), assigns the work, collects results, has
  the results it marked important reviewed by a different agent, sends revisions back or
  decides itself when reviewer and author keep disagreeing, writes the final document, and
  saves a summary to memory when you allowed it.
- **Agents work together.** Inside a task an agent can ask a teammate a question or delegate
  a sub-task, when its delegation settings allow it. Every exchange is a stored message:
  assignment, question, answer, delegation, review request and result, memory share,
  completion, failure.
- **Loop protection.** Limits on delegation depth, on delegating back to an agent already in
  the chain, on the third near-identical request to the same agent, on tasks and messages per
  objective, on model calls, tool calls, attempts and revision rounds per task, on time per
  task and per objective, and on restarts that make no progress. A reached limit is shown as
  such. Finished work is kept and used; a result its reviewer rejected is not.
- **Watching and stepping in.** Pause, resume (with the time the objective had left), cancel
  (with confirmation), run a single task again, run an objective again, or delete it. The
  objective screen has four tabs: the plan as a tree with attempts, revisions and verdicts; the
  conversation between agents, filterable by message type; the execution log, including every
  point where data left the phone; and the result, rendered as Markdown with Copy and Share.
  Each task has its own screen with its instructions, result, reviews, messages and the
  agent's full transcript.
- **Running with the screen off.** While an objective runs, a notification shows its progress
  and a Pause button. The app asks for the notification permission once, the first time.
- **Crash recovery.** Work is saved step by step. Work found running after a crash is marked
  interrupted and waits for you to resume it, or continues by itself when "Resume interrupted
  tasks" is on in Settings. A step that keeps crashing is retried a bounded number of times.
  An objective with only bookkeeping left (no agent work) is finished at the next start either
  way.
- **Knowledge.** The Director's summary of an objective is saved once and updated in place
  when a task is run again and the result changes. A summary whose text you edited is left
  as you wrote it. The objective's status says exactly what was and was not saved.
- **Dashboard.** "Working now" shows each agent's task and current step, and messages between
  agents pulse along the edges of the network.
- **Simulator.** With no model configured, the built-in simulator plays every role, so an
  objective can be tried end to end offline. Its plans and documents are labelled as simulated.

### How it was verified

| Check | Result |
|---|---|
| Unit and UI tests, all modules | 1,497 pass on a fresh run: core 11, test kit 64, framework 356, memory 107, providers 202, Claude adapter 89, data 297, device 85, app 286. The app and framework suites were re-run several times with no flaky results |
| Storage | The Room task and message stores pass the same contract suites as the reference implementation. Migrations 3 → 4, 1 → 4 step by step, and 1 → 4 directly were tested with data in every table |
| Orchestrator | The whole Director flow runs in tests on the simulator and on scripted model replies: planning, retries, reviews, revisions, arbitration, delegation, limits, pause, cancel, run again and recovery |
| Crash simulation | An independent harness killed the app at each of 15 points while an objective finished, once or every time, under different limits and settings, plus store errors at every write: several hundred scenarios. Across all of them no summary or announcement was duplicated, every objective that could finish finished, and recovery never started agent work you had not allowed |
| Upgrade on the emulator | 0.4.0 installed over 0.3.0: agents, memories and the "Team knowledge" space kept; the database moved to version 4 on first start |
| On the emulator | Two objectives run with the simulator. A one-task objective with knowledge saving finished in 39 s and saved one summary to "Team knowledge". A three-part objective ran three agents, a review sent one result back, the revision was approved, and the final document was written (1 min). The progress notification with its Pause button appeared after the one-time permission request. Nothing left the phone, and no crash was logged |
| Independent review | An adversarial review of the orchestrator found 11 problems (1 critical, 6 major). Six rounds of fixes followed, each checked by separate verifiers who re-ran the earlier reproductions and wrote new ones |

What the review found and what was fixed:

- A crash or a pause and resume restarted the objective's clock and did not count the
  interrupted run, so a step that kept crashing could run forever. Interrupted runs now count
  as attempts, the time left is kept, and restarts without progress are capped.
- An objective limit (time, messages) threw away results that were already finished and
  failed the objective. Finished results are now kept and used; a result its reviewer rejected
  is not, and one still waiting for changes is used with the reviewer's issues attached.
- Briefs had no size budget, so a large set of results could fail an objective whose work all
  completed. Every brief now has a budget, and long results are shortened with a note.
- Running a task again while the objective was finishing could be lost; a delegated task could
  be left running when the task that delegated it stopped; a teammate's error text reached
  the next brief unquoted; questions to teammates were not counted against the asking task's
  limits. All fixed.
- Plan problems were not bounded and a plan with more reviews than the task limit allows
  failed. Reviews are now kept in plan order while they fit, and the rest are named as not
  reviewed.
- The fix rounds then hardened the end of an objective: the summary is never saved twice even
  if the app dies mid-save, the end is announced exactly once, and a storage error while
  finishing no longer turns a finished objective into a failed one.

### Not verified

- How well real models plan, review and arbitrate. The pipeline was exercised with the
  simulator and with scripted model replies, not with live providers. Small local models are
  expected to struggle with the Director role.
- Long objectives on a phone with aggressive battery management. The foreground service was
  started on the emulator, not on a physical device.
- Nothing has run on a physical phone.

### Known rough edges

- The task lists on the objective screens reload whole tasks, results included, whenever any
  task changes. Objectives with many large results will make those screens slow. Scheduled for
  Phase 6.
- An objective runs at most 2 tasks at the same time by default ("Tasks at once" in
  Settings > Orchestration limits). Reviews take places from the same task limit as the work.
- The notification is started only while the app is on screen, as Android requires. An
  objective resumed automatically after a crash gets its notification once you open the app.
- If the app is killed at the exact moment an objective ends, again and again, the activity
  log can show "Objective completed" more than once. The message to you is sent once.
- Records of saved knowledge number results by run ("final result 3"), so numbers can skip
  when a run ended without a result.
- If you edit the Director's summary and another agent then rewrites it, the summary is left
  as the agent wrote it, and the status still says it holds your version.
- If saving knowledge is refused because the Director lost access to the space, the refusal is
  logged, but the objective's status does not mention it.

## Phase 5: the phone operator (complete)

### What works

- **One gate for every tool call.** Whatever an agent wants to do on the phone passes the
  permission broker, in this order: the agent is switched on, the tool is switched on for that
  agent, the master switches and local-only mode allow it, the agent holds the permission for
  it (for that one folder or that one app where it applies), and anything consequential is put
  to you with the exact action, every time, whatever was allowed before. The request, your
  answer and the result are logged.
- **Two master switches, both off after installing.** Settings > Phone operator turns the phone
  tools on. Screen control, below it, additionally lets agents use other apps' screens. With
  both off the app behaves as in 0.4.
- **Fourteen permissions,** each with a plain description: read the workspace, change the
  workspace, read a shared folder, change a shared folder, see photos and videos, open apps and
  links, prepare messages, install and remove apps, read web pages, see an app's screen, use an
  app's screen, run JavaScript, run shell commands, run Termux commands. Only reading the
  workspace is given from the start. When an agent lacks one, its task waits and you choose:
  once, for this task, always, or deny. Agents can ask for a permission and say why (shown as
  the agent's own words); they can never give themselves anything. Tools > Allowed lists what
  each agent may do and revokes it, one permission or all of them.
- **Approvals.** A badge in the app's frame, an Approvals list and an Approval screen that
  shows the agent, the action in full, where data would go and the agent's reason. A
  notification tells you a request is waiting; it only opens the app, it cannot approve. A
  request raised in a chat also appears in that chat. While a request waits, the task's and
  the objective's time limits are paused. A request nobody answers is refused after 30 minutes
  (Settings > Orchestration limits > Approval time-out).
- **After a Deny** the same agent cannot ask for the same permission and target again for 10
  minutes. "Let it ask again" on the refused request (Tools > History) ends that at once.
- **Workspace.** A private folder for agents' files, with a file manager: browse, read, import,
  share, move to trash, restore, empty the trash. A file an agent replaces or edits is kept in
  the trash first. If the app is killed in the middle of a change, the file is in its place or
  in the trash, never lost; "Empty the trash" deletes only what you were shown.
- **Folders you choose.** Pick a folder with Android's folder picker in Tools > Folders, mark it
  read-only if you like, and say which agents may use it. Deleting or replacing a file there
  asks you every time, because shared folders have no trash.
- **Photos and videos.** Agents can list them (name, date, size) and copy one into the
  workspace, once you allow photo access.
- **Apps and links.** List and open apps, open web and map links, prepare an email, a text
  message or a dial screen (you send it yourself in that app), share text to an app. Any other
  kind of link, and installing or removing an app, asks you every time, and Android asks again.
- **Web pages.** Read a page as text, or open it in the browser. Addresses inside your network
  or on the phone itself are refused.
- **Screen control.** With Android's accessibility service enabled and an app authorised in
  Tools > Screen, an agent can read that app's screen and tap, type, scroll and go back in it.
  Each app starts on "Ask before every action": every action shows you the window's text and
  the control, and is carried out only if the window still shows the same when you answer. A
  banner "Agent is operating <app> · Stop" is on screen while it works, and Stop works at once.
  The operator never touches this app, Android's settings, permission dialogs, the installer,
  the lock screen or password fields.
- **Scripts.** JavaScript in a sandbox with no access to the phone beyond the workspace, with
  limits on instructions, time and memory. Shell commands in the workspace and Termux commands
  ask every time, with the exact command. Two things hold however a command is written: from
  the moment you are asked until the command ends, nothing else can change the workspace (if
  something changed while you decided, the command does not run), and everything the command
  starts is stopped when it ends, including work sent to the background. For a plain
  `sh file` command the approval shows that file as the script that runs; for anything else it
  says the app cannot be sure which files run and shows its best reading. Many doubtful
  commands are refused before you are asked.
- **Local-only mode** blocks everything that can send data off the phone: web pages, links, the
  browser, handing text or files to other apps, acting on another app's screen, shell and
  Termux commands. What does leave is logged where it happens, with the agent and the task.
- **Tools section.** All tools (what exists, how risky it is, which agents have it, and what
  Android still has to allow), Allowed, Folders, Screen, History.
- **Starter team.** The phone tools are switched on for the Operator agent only, and it still
  needs each permission from you.

### Installing 0.5.0

0.5.0 is the first build signed with a key only you hold instead of the public development
key, so it does not install over 0.4.x: uninstall the old build once, which deletes its agents,
memories and keys, then install 0.5.0 and enter your provider key again. Builds made by GitHub
Actions still use the development key until the four signing secrets in the README are added.

### 0.5.1

Adds the app's launcher icon: the Director at the centre with three agents on a ring around it,
in the app's own colours, plus a one-colour version that Android 13 and later use for themed
icons. It installs over 0.5.0 and keeps your data.

### 0.5.2

The app's internal Android name changes from `com.aicontrolcenter.app` to
`com.aicontrolcenter.hq`. Some phones refused to install anything under the old name (a test
app with the old name and no content was refused too, while the same app under another name
installed). Android treats the new name as a different app, so 0.5.2 does not update 0.5.0 or
0.5.1: it installs beside them, with its own data. What the app protects from screen control
and how it finds its own services follow the name Android reports at run time, so nothing else
changes.

### Still marked "(test)"

Controls that do nothing yet carry "(test)" in their label. In 0.5.0 these are three fields in
the model editor: Vision, Reasoning and Coding. Nothing reads them yet.

### How it was verified

| Check | Result |
|---|---|
| Unit and UI tests, all modules | 2,480 pass on a fresh run without the build cache: core 82, test kit 118, framework 755, memory 107, providers 227, Claude adapter 89, data 339, device 333, app 430 |
| Storage | Schema 5 adds four tables: permissions given, requests to you, shared folders and apps authorised for screen control. Migrations 4 → 5, 1 → 5 step by step and 1 → 5 directly were tested with data in every table, and the migration runs exactly the exported statements |
| Instrumented tests on the emulator | The shell's process-stopping and home-folder test (10 cases) and the database tests (21) pass on Android 14 |
| Shell guarantees on the emulator | 14 ways of escaping a command (background jobs, `setsid`, `nohup`, double forks, processes that ignore stop signals, processes that keep starting new ones) left nothing running, at the end of the command, at its time limit and after Stop; the app's own processes were never touched. 105 plain `sh file` commands ran exactly the file shown. 13 ways of locking or replacing the shell's home folder did not stop the next command |
| Release build | Signed with the new private key; the manifest has the same 13 permissions and the same three exported parts as before (the main screen, the accessibility service, and the AndroidX profile installer) |
| End-to-end on the emulator | The signed build was installed fresh on Android 14 (installing it over 0.4.1 is refused, as it must be with a new key) and driven through a scripted stand-in for a model server: permission requests answered once, always and deny, "Let it ask again", revoking; the Workspace with trash, restore and emptying; shell approvals for a plain and a non-plain command, and a command that did not run because the workspace changed while you decided; JavaScript; local-only mode; web pages; screen control of SIM Toolkit (reading it, a tap that asked first and showed the window's text, Stop on the banner, Resume); and force-stopping the app while an approval waited (the request closed as "No longer waiting" and nothing ran). Nothing consequential ran without approval. Seven minor problems were found; they are under Known rough edges |
| Independent review | An adversarial review of the phone operator found 32 problems. Five rounds of fixes followed. Separate verifiers checked each round, re-running the earlier reproductions and writing new attacks: three (security, Android, integration) for the first four rounds, and two (the whole test suite with probes, and the emulator) for the last |

What the review found and what was fixed:

- Approvals could outlive their call, wait without pausing the task's clock, or be raised
  again right after you refused. A request now lives exactly as long as its call, waiting
  costs the task no time, and a refusal holds for 10 minutes unless you let the agent ask again.
- Replacing or editing a file could lose the old version if the app died at the wrong moment.
  Every replacement now keeps the old version in the trash first, in an order that leaves the
  file in its place or in the trash at every step; this was checked at 78 kill points.
- Screen control could act on a row that had been recycled for other content between the
  approval and the tap, or miss a price on a tappable row. It now checks the row again before
  every step and treats amounts and prices anywhere in the window as consequential.
- Approval previews could be made to look as if a value ended early, using quote look-alikes.
  Such characters are now shown by their code.
- The shell tool was the hardest part. Reading a command to find which scripts it runs turned
  out to be impossible to do completely: each round's verifiers found new spellings that ran a
  script the approval did not show. So the approach changed to guarantees that do not depend
  on reading the command (nothing else changes the workspace while you decide and while it
  runs; everything it starts is stopped), and the approval now claims to know the script only
  for the plain `sh file` form.
- The JavaScript sandbox could be kept busy past its limits by built-in loops and very large
  values. It now counts every call into the script's own code, and checks memory as it goes.

### Not verified

- Nothing has run on a physical phone. Everything on a device ran on one software-emulated
  Android 14 emulator, whose shell is Android's own mksh. Other phones' shells and vendors'
  accessibility behaviour may differ.
- Real models driving the phone tools. The tools were driven by tests and, on the emulator,
  by a scripted stand-in for a model server; how well a real model chooses and asks for tools
  is not known yet.
- Termux, installing and removing apps through Android's installer, and photo access were not
  driven on the emulator.
- Parts of the end-to-end run: "Allow for the rest of this task" (it is offered only inside a
  task, and the run used a chat), reading a public web page (the emulator has no internet), and
  screen control of Android's Settings, which that emulator image does not have; the refusal was
  checked through the tools that name it. Screen control was tried on SIM Toolkit only, the one
  other app on the image.

### Known rough edges

- A JavaScript loop made only of the engine's own built-in functions can still keep a script
  thread busy. After two such scripts no new script starts until the app is closed and opened
  again; the refusal says so. Moving scripts into a separate process that can be ended is
  planned for Phase 6.
- For a shell command that is not the plain `sh file` form, the scripts the approval shows are
  the app's best reading, and it says so. The reader also refuses some harmless commands.
- If you or an agent change anything in the workspace while a shell command waits for your
  answer, the command does not run and the agent has to ask again. While a command runs (about
  a minute at most) the Workspace screens and other agents' file changes wait for it.
- A shell command that leaves a folder in its home folder that cannot be deleted at all (a path
  too long to name) leaves it in the app's cache until Android or you clear the cache.
- An approval nobody answers is refused after 30 minutes (Settings > Orchestration limits >
  Approval time-out).
- The 10-minute window in which an agent's bulk changes are counted runs on the clock and is
  not paused while an approval waits.
- A one-line JavaScript did not finish within the default 5-second limit on the emulator,
  because the limit includes starting the script engine; with 10 seconds it did. The answer
  then says the script did not stop in time, which is misleading. Not yet tried on a phone.
- The screen-control banner and its notification end 30 seconds after the agent's last screen
  call, also while one of its taps waits for your answer, so a tap you approve later runs
  without the banner. Stop in Tools > Screen always works.
- Force-stopping the app makes Android switch off its accessibility service; you turn it on
  again in Android's accessibility settings.
- A screen call right after opening an app can be refused because the app is not in front yet;
  the agent has to try again.
- With Android's permission screens in front, screen calls say that no app window is in front
  instead of naming it protected. Nothing is read.
- Reading a page at a private address first asks you for the page-reading permission, and is
  refused only after you allow it.
- On the emulator Android once reported the app as not responding at a cold start. Android's
  own apps did the same at that moment, so it is most likely the emulator's speed.

## 0.6.0-preview5: the on-phone team (preview; nothing of it has run on a real phone)

### What it is

- **On this phone** (Models > On this phone, or Settings > On this phone). The app can download
  two models that run on the phone itself, a "worker" and a "checker" (a few GB each, from
  pinned addresses with a SHA-256 check; a download goes on where it stopped). A file can also
  be added from the phone. Each model can be deleted, tested ("Test this model", with "Copy
  report") and stopped. A numbered set-up list (five steps) shows what is done.
- **"Use my on-phone team".** Every agent then uses the worker and the Reviewer the checker. No
  agent, fallback or helper call is left on a model off the phone, so nothing of the team's work
  leaves the phone. "Go back" gives the agents their earlier models.
- **The engine.** llama.cpp runs in separate app processes, one answer at a time; one model or
  two stay loaded depending on free memory; a model unused for 15 minutes is unloaded. A model
  that ends twice while loading because its code crashed is loaded with the plain processor code
  from then on ("safe mode"). Stop on a loaded model holds: work that needs it waits until you
  test it again.
- **Rules for small models.** Short briefs, no tools on planning and review calls, small plans,
  one on-phone task at a time.
- **No time limits for on-phone work** (your decision of 4 December 2026). An objective whose
  every switched-on agent runs on the phone has no time limit, and no on-phone step or
  teammate's answer has one. The counts of tasks, messages, model calls and tool calls, a guard
  against the same tool call repeated three times, and your Stop still end it. The objective
  screen says "Time limit: none" and how long it has been working. An objective of a team that
  only partly runs on the phone keeps the general limit.
- While a model downloads or is tested, the app keeps running in the background with a
  notification. A download that waits for Wi-Fi or a connection does not keep it running; it goes
  on while the app is open or the next time you open it.

### How it was verified (on the build machine only)

| Check | Result |
|---|---|
| Unit and UI tests, all modules (JVM and Robolectric) | 4,302 pass, 0 fail |
| Engine process tests on the Android emulator (x86_64) with a tiny test model | 7 pass, run before the parts were merged; not run again on the merged app |
| The real worker and checker models behind llama.cpp's server on the build machine (Linux, not a phone), with exactly the requests the app builds | Planning, review, decide and tool calls gave usable answers; each call took 92 to 806 seconds on a busy 4-core machine |
| One small objective step through the app's real provider and those models | Passed (a file was saved) |

### Not verified

- **Nothing of this has run on a real phone.** The arm64 engine libraries were never executed
  anywhere. Speed, memory, heat, battery use, low-memory kills and work with the screen off on
  your phone are unknown.
- Real downloads of the multi-GB files, the wake and Wi-Fi locks, the free-space reading and the
  file picker were tested only on the build machine (Robolectric and a local server).
- The merged app was not installed on the emulator for this release (the build machine was busy
  with model runs), so the merged "On this phone" screen was only seen in screenshot tests.
- Whole objectives run by the on-phone team are tested separately and not reported here.

### Not built

- Heat and battery-saver warnings, a storage card beyond the free-space line, a smaller checker
  and a larger (9B) worker in the catalogue.
- A "Start" button for a stopped model: "Test this model" starts it again.
- The full report of a model test is kept only until the app closes; after that only whether it
  worked is shown.

## 0.6.0-preview6: shell commands no longer ask

- Shell and Termux commands now run without asking you each time; turn on Settings › Phone operator › "Ask me before each shell command" to be asked again (checked with unit tests only, not yet on a phone).

## 0.6.0-preview7: no questions except the list, no work limits

- **What asks you.** Agents ask you only before: sending a text, an email or a chat message, or
  making a call; buying or paying anything; and dangerous Settings pages (factory reset, screen
  lock and fingerprint, removing an account, giving other apps special powers such as device
  admin, accessibility, notification access, installing unknown apps or default apps). Shell
  commands ask only while you keep "Ask me before each shell command" on.
- **What no longer asks.** No permission questions per agent or per task, and no "Allow just
  this once": agents simply have every tool you switched on for them. Files, scripts,
  JavaScript, opening apps, taps in ordinary apps, web pages and the rest run without asking;
  each is still in the activity log, and what used to ask is logged as "Done without asking".
- **Still never done:** typing into password fields, using the lock screen, operating this app.
  Android's own dialogs (permissions, installing apps) stay Android's.
- **No work limits.** No count of tasks, messages, model calls or tool calls and no time limit
  stops an objective or a chat, and an agent's own "delegation depth" is no longer read. What
  stops work: your Stop, Pause and Cancel, Phone operator off, today's money limit for cloud
  models, and the loop guard, which now also stops a short cycle of calls that keeps getting the
  same answers (for example read the screen, tap Next, nothing changes, again and again).
- **Old data.** Permission questions and approvals left waiting by an earlier version that are no
  longer needed are closed as allowed at start-up and logged; old permissions and backups still
  load.
- **How it was checked:** unit and screen tests on the build machine only (word lists, Settings
  pages and phone apps on made-up screens). Not checked on a phone or emulator: whether real
  apps' buttons and Settings pages are read as expected, so a question may still be missing or
  extra on some phones. Measured on the build machine: 4,330 unit and screen tests, 0 failed
  (1 skipped), every module run again from scratch; the debug and the signed release build
  succeeded.

## Fewer tokens, fact checks and web look-ups (5 December 2026)

- **Fewer tokens for cloud models.** Shorter cloud prompts, one-call answers where one call is
  enough, and early work handed in instead of being asked for again. The repeated start of each
  prompt stays the same between calls, so a provider that caches it can reuse it.
- **Fact check.** A result that states facts is checked a second time, for its facts only, by the
  same reviewer. It passes only when both checks pass; the problems both checks found go back in
  one revision. A fact check that cannot be read leaves the decision to the first review and says
  so.
- **Web search.** Agents can search the web with "web.search". Without a key they search
  Wikipedia; with your own Brave Search key (Settings > Web search) they use Brave's web search,
  never its AI answers. The search words are cleaned before they leave the phone. A Wikipedia
  article address is read as plain text through Wikipedia's own API. Web reading and searching
  need the phone operator switch, as reading pages always did, and local-only mode blocks them.
  The page's title and link labels reach the model inside the data frame with its text.
- **Look-up before a fact check.** Before a fact check, the reviewer names up to 3 statements it
  cannot be sure of. The app searches for each one (2 results each, about 1,000 tokens in all)
  and gives the results to the fact check as data. A statement the search does not confirm
  becomes a note, not a reason to revise. You can turn this off under Settings > Web search
  ("Look facts up before a fact check"). It runs only while the phone operator is on and the
  Reviewer has its "Search the web" tool switched on (new Reviewers get it; switching it off in
  the agent's settings stops the look-ups). Local-only mode skips it. Work that used your shared
  folders, photos, the screen, memories (searched, or recalled automatically when they are
  yours or came from a share or folder pick-up) or a file shared from another app is not looked
  up: the review task says "Facts were not looked up: this work used your private files." and
  no question is added. Automatic recall is only remembered while the app runs.
- **Measured on the build machine** (a scripted team, not real models; input tokens estimated
  as 4 characters a token; outputs not counted), for the same objective:

  | Version | Model calls | Input tokens |
  |---|---|---|
  | 0.6.0-preview7 | 73 | 515,203 |
  | Fewer tokens | 49 | 259,601 |
  | Plus fact check | 53 | 273,027 |
  | Plus web look-up | 57 | 293,720 |
  | After the review fixes (older results cut less) | 57 | 406,766 |

  With the look-up, the 4 look-up calls take about 7,800 tokens and the 4 fact checks about
  16,600 (about 850 more each, for the results); the search tool's description adds about 4,700
  to research calls. About 320,000 of the 406,766 tokens are the repeated start of prompts.
  The objective planned as two tasks: 47 calls, 362,504 tokens (249,458 before the review fixes).
- **Cutting older tool results was narrowed after review.** The first version cut every long
  result of a model off the phone to 600 characters as soon as the model made its next calls;
  an answer comparing pages then saw fragments of them. Now the results of the last 3 rounds of
  calls are always whole, older ones are cut only while all results in a request pass 30,000
  characters (the oldest first), and the first call of a run that goes on from earlier work and
  the closing "hand in what you have" call read every result whole. Reading again a result the
  app cut does not count as going round in circles (once per result). The earlier saving
  (about 113,000 tokens on this objective) was measured with a scripted model that never reads
  a page again, so what re-reading would have cost was not measured; the new numbers above are
  measured the same way, without re-reads.
- **The closing "hand in what you have" call** keeps the run's tool definitions and allows no
  tool call, instead of sending none: the start of the request stays the same for a provider's
  cache, and providers that want tool definitions with earlier tool calls get them. Not tried
  against the real providers.
- **Not checked:** nothing was run on real models, on a phone, or against the real Wikipedia or
  Brave Search services (only fakes and a local test server). How well a real model picks what
  to look up, and how much the look-up improves fact checks, is not known yet.
- **Tests:** 4,370 unit and screen tests, 0 failed (1 skipped), every module run again from
  scratch; the debug build succeeded. After the review fixes: 4,379 unit and screen tests, 0
  failed (1 skipped), every module run again from scratch; the debug build succeeded.

## 0.6.0-preview8: Qwen4, a newer engine, fewer tokens, fact checks, web search

This release joins two pieces of work: Qwen4 with a newer on-phone engine, and the token saver,
fact check and web search described in the section above.

- **Qwen4 as the suggested worker.** "On this phone" now offers Qwen4 35B-A3B (21.3 GB in two
  files; the download asks for about 22.3 GB of free room) as the suggested worker, Qwen3.5 4B
  (2.7 GB) as the smaller and quicker one, and Gemma 4 E4B (5.2 GB) as the checker. Qwen4 and
  the checker are too large to stay loaded together, so they take turns. Sizes are shown in
  decimal GB, like the phone's own settings.
- **Models in several files.** Each file is downloaded on its own, goes on where it stopped,
  and is checked with its own SHA-256. Delete, Cancel and the storage count cover every file.
  One part of a split model cannot be added from the phone.
- **Newer engine.** llama.cpp moved to a105b19, which can run Qwen4. The engine no longer
  re-sends a model's earlier thinking, and the phone libraries were rebuilt.
- **Fewer tokens, fact check, web search and look-up:** see the section above. Measured with a
  scripted team (not real models), the same objective took 57 model calls and about 406,800
  input tokens, against 73 calls and 515,200 in preview7.

### How it was checked (build machine and emulator only)

| Check | Result |
|---|---|
| Unit and screen tests, every module run again from scratch | 4,399 pass, 0 fail (1 skipped) |
| Engine process tests on the Android emulator (x86_64, tiny test model) | 7 pass |
| The app on the emulator (the same code before the version number changed) | Starts; Dashboard, "On this phone" (Qwen4, Qwen3.5 4B, Gemma 4 E4B, set-up steps, storage) and Settings > Web search look right; no crash |
| Qwen4 on the build machine (Linux, not a phone) with the newer engine | Loaded, about 9.5 GB in memory, wrote 6.5 to 6.9 tokens a second, and answered 4 of the app's requests correctly (a tool call, a plan, two reviews). A small part of its second file was not downloaded for this check |
| Whole objective on real models through the app's code (build machine, newer engine with the app's engine settings; worker Qwen3.5 4B, checker Gemma 4 E4B) | "Write a three-item packing list and save it as packing.md": 3 of 3 runs finished without help, each wrote a file with 3 items, in 5.7 to 7.1 minutes and 6 to 7 model calls |

The debug and the signed release builds succeeded.

### Not checked

- **Nothing ran on a real phone.** The rebuilt phone (arm64) libraries were never run, and
  Qwen4 never ran on Android. Speed, memory, heat and battery on a phone are unknown.
- **Qwen4 in a whole objective**, and a real download of its two files.
- **The fact check, the look-up and the hand-over between worker and checker on real
  models.** In all three packing-list runs the Director decided the task needed no review, so
  no review, fact check or look-up ran and the checker model was never loaded.
- **Real web searches.** Wikipedia and Brave Search were only tried against fakes and a local
  test server.
- The acceptance runs used the engine through its multi-model mode on the build machine, not
  one engine process per model as on the phone.

## 0.6.0-preview9: tasks that finish honestly, and a Coder

The aim of this release: you put an objective in and the team does it without you watching,
including writing and running small programs. Nothing of it has run on a real phone yet.

### What changed for you

- **Done / Not done, checked by the app.** Before a task's result is accepted, the app looks
  for itself: files the task had to save must exist and not be empty, and code work must have
  run cleanly after the last change to the code. If something is missing, the agent gets one
  more turn to do it ("Not done yet: ..."); if it is still missing, the result is used but
  marked "Not verified by the app". The final answer starts with a short "Checked by the app"
  block (files written, code run and whether the last run was OK, what was not done), written
  by the app, not by a model. An objective where some tasks failed says "Partly done: N of M
  tasks completed." instead of looking finished. A result that says files or folders were
  changed when no task changed any is flagged.
- **Review loops end.** The reviewer now reads the files the task wrote (short excerpts) and the
  app's record of what changed, so it no longer asks for file contents or proof. If a reviewer
  raises the same concern again, or nothing changed since its last "revise", the result is used
  with the reviewer's concerns attached instead of going round again. No count of rounds: it
  ends when nothing moves.
- **The fact check never searches the web with your private notes.** Work that read your files
  (including file edits) skips the web look-up; the activity log says "Facts were not looked up:
  this work used your private files." The fact check runs only for results with sums, money,
  units or public facts, and a "revise" from it counts only when it names a different value.
- **Recovery after a failed task.** When a task fails at the work itself (empty or cut-off
  answer, stuck, the same failure again), the Director is asked once for replacement tasks;
  later tasks then wait for the replacements. A replacement that fails the same way is not
  retried. A Director whose model is only not answering is waited for.
- **Loop guard that looks at progress, not counts.** A run stops only when it keeps getting the
  same error (4 times in its last 8 failed calls, counted once per turn, so several calls in
  one turn count once) or keeps repeating the same turn with nothing new happening. It then
  hands in what it has. A run that keeps making progress is never stopped. An answer that only
  announces work ("I will now...") gets one "Do it now with your tools" turn.
- **A Coder in the team.** The starter team now has a Coder (existing installs get one once,
  on the Operator's model; if you delete it, it does not come back). It writes a program, runs
  it, reads the error, fixes it and runs it again, and does not say it works unless the last run
  shows it. Plans now say which code can run (JavaScript in the sealed sandbox; Python, Node or
  shell only when Termux is set up), and code work goes to agents that can run code.
- **File edits.** New "workspace.edit": exact find-and-replace in a file, all changes or none,
  with the old version in the trash; a failed edit says which line is closest. Files can be read
  by line numbers. An agent may replace a file this objective wrote without asking for
  "overwrite"; your own files are never written empty. The Writer can now read files as well as
  save them.
- **Run files and tests.** "scripts.run_js" can run a saved .js file from the workspace (the
  exact text that was checked), pass it arguments, and run built-in test/assert checks; a failed
  test makes the run fail. Node habits (require, fs, process) get a hint on how to read and
  write files in the sandbox. Code written by agents still runs only in the sealed sandbox
  process or in Termux, never with access to this app's own data.
- **Termux project mirror.** "termux.run" with a project folder copies only this objective's
  own files into Termux's home, runs the command there (with a time limit for each command,
  no input), and copies new or changed text files back (your existing files are never replaced;
  the replaced version of the objective's own files goes to the trash). Background jobs can be
  checked and are stopped when you pause or stop the objective. A Termux program that sends a
  text or email asks you first, as always. Termux is used only through its official
  RUN_COMMAND intent and is not offered to agents until it is set up. Tools > All tools has a
  "Check Termux" button (once Termux's permission is allowed) that says what works and what
  to install.
- **What asks you is unchanged:** texts, calls, email, buying or paying, and the dangerous
  Settings pages. No new questions and no work limits were added.

### Before and after, on real models (build machine, not a phone)

Nine objectives (coding, note clean-up, a wrong file name, a budget, a trip plan, a vague folder
request, ordered steps, prime numbers), worker Qwen3.5 4B, checker Gemma 4 E4B, review on, the
owner never answering, 25-minute cap, Termux not installed, no real web. One run per objective
per build, so single numbers are partly chance.

| | preview8 | preview9 first run | preview9 after the bench fixes |
|---|---|---|---|
| Objectives 1-8 finished | 5 of 8 (3 stuck in review loops) | 6 of 8 (2 stuck) | 8 of 8 |
| Finished and correct (files recomputed) | 4 of 8 | 5 of 8 | 8 of 8 |
| New coding objective (primes) | - | done and correct, 6.8 min | not run again |
| Time, objectives 1-8 | 143.3 min | 126.1 min | 98.0 min |
| Model calls, objectives 1-8 | 109 | 103 | 87 |
| Tokens in / out, objectives 1-8 | 407,057 / 33,384 | 374,444 / 28,819 | 317,729 / 24,446 |
| Web searches of private notes by the fact check | 13 | 0 | 0 (no review was planned) |

The last column mixes two builds: only the three objectives that were stuck or wrong (note
clean-up, trip plan, vague folder) were run again on the final code; the other five are the
first preview9 run. A plan request is about 109 tokens bigger (measured), and every Writer
request about 490 tokens bigger now that it can read files (measured); the note clean-up that
this fixed went from 25 minutes stuck to 6.2 minutes and 5 calls.

### Known problems in this release

- When an agent hands in "created todo.txt" without the text, the final answer can show
  placeholder bullets instead of the file's lines (the files themselves are right).
- A work brief can say "The workspace is empty." when the app skipped the listing; small models
  read the named file anyway in every bench run, but it is wrong.
- Work that only makes folders and moves files gets no "Checked by the app" block.
- "With 4 friends" was read as 4 people in two of three trip runs; the plan keeps your words
  now, but the model's reading is not fixed.
- The app's record of what each task changed is kept in memory only: after a restart the check
  uses the workspace listing alone. Files written by a program are not in the record one by one.
- Files copied into Termux can be read by anything else you run in Termux. The reviewer's file
  excerpts go to the reviewer's model, which may be a different cloud provider than the author's.

### How it was checked (build machine only)

| Check | Result |
|---|---|
| Unit and screen tests, every module run again from scratch | 4,531 pass, 0 fail (1 skipped): core 219, framework 1,311, memory 107, provider modules 263 and 90, testkit 185, data 497, device 400, brain 94, app 1,365 |
| Real-model bench, build machine | see the table above |
| Debug and signed release builds | both succeeded |

### Not checked

- **Nothing ran on a real phone,** and nothing ran with real Termux (its scripts ran only under
  bash on the build machine): copying into Termux, background jobs, stopping jobs, and the
  Check Termux button on a device are unknown.
- **Qwen4** was not used in any preview9 run.
- **Real web search:** the bench had no internet for the agents.
- How often the loop guard, the "do it now" turn, the follow-up check, recovery and the review
  exits fire on real runs: most of them showed up once or not at all in the bench.
- Five of the nine bench objectives were not run again on the final code.
- **The emulator:** this build was not started on the emulator; the software-emulated Android 14
  image did not finish starting within 20 minutes, so the Agents list with the Coder and the
  Termux row were not looked at on a screen (only in tests on the build machine).

## 0.6.0-preview10: final answers that quote the files, and folder work that is checked

A small release on top of preview9 that fixes what the preview9 bench re-run found. Nothing of
it has run on a real phone yet.

### What changed for you

- **The final answer shows what the files say.** When the team wrote files, the Director's
  final answer now gets short excerpts of those files (text files only, the start and the end
  of each, 1,500 characters in all, 900 when the model runs on this phone, up to 4 files,
  documents before code). It is told never to write placeholders such as "[item 1]": it quotes
  the files or the results, or names the file. Before, an answer could show placeholder bullets
  even though the files were right.
- **No false "The workspace is empty."** A work brief says this only when the app really
  listed the workspace and found nothing. When the listing was skipped or refused, the line is
  left out.
- **Folder work is checked too.** The "Checked by the app" line now counts folders made and
  files moved ("made 4 folders, moved 5 files"), so a task that only sorts files into folders
  gets the app's block like any other.
- **Counting people.** The planning rule now says to state who is counted: "with 4 friends"
  means you + 4 friends = 5 people.
- **What asks you is unchanged:** texts, calls, email, buying or paying, and the dangerous
  Settings pages. No new questions and no work limits were added.

### Token cost of these changes (measured on the bench)

- Every plan request is 25 tokens bigger (the counting line; the estimate was 22).
- The final-answer request is 232 tokens bigger on average (from +5 to +368 over 7
  objectives), because it now carries the file excerpts. Part of that is the workers' results,
  whose length differs from run to run.
- Work briefs lost the false "The workspace is empty." line (about 25 tokens) where it was
  wrong.

### Before and after, on real models (build machine, not a phone)

The same nine objectives and settings as preview9: worker Qwen3.5 4B, checker Gemma 4 E4B,
review on, the owner never answering, 25-minute cap, Termux not installed, no real web. All
nine ran on the final preview10 code. One run per objective per build, so single numbers are
partly chance. "Correct" means the files were recomputed by hand, not only by the bench script.

| # | Objective | preview8 | preview9 (first run) | preview10 |
|---|---|---|---|---|
| 1 | Savings by code | done; number right, no script; 10.1 min | done, right; 18.7 min | done; number right, the script ran but was not saved as a file; 11.6 min |
| 2 | Temperatures by code | done, right; 14.4 min | done, right; 11.0 min | done; celsius.txt right, but the saved program does not run in the app; 22.7 min |
| 3 | Note clean-up | stuck (right at ~7 min); 25 min | stuck, wrong; 25 min | done, right; 6.6 min |
| 4 | Wrong file name | done, right; 8.3 min | done, right; 11.6 min | done, right; 6.4 min |
| 5 | Budget | done, right; 16.5 min | done, right; 11.0 min | done, right; 8.3 min |
| 6 | Trip for me and 4 friends | done, wrong ($288); 19.0 min | done, wrong ($288); 13.6 min | done, right ($360); 13.3 min |
| 7 | Vague folder request | stuck (right at ~10 min); 25 min | stuck, nothing changed; 25 min | stuck at the cap, but the files were right at ~10 min; 25 min |
| 8 | Ordered steps | stuck (right at ~7 min); 25 min | done, right; 10.2 min | done, right; 10.6 min |
| 9 | Prime numbers by code | - | done, right; 6.8 min | done, right; 9.1 min |

Objectives 1-8 together:

| | preview8 | preview9 (first run) | preview10 |
|---|---|---|---|
| Finished | 5 of 8 | 6 of 8 | 7 of 8 |
| Finished and correct | 4 of 8 | 5 of 8 | 7 of 8 (8 of 8 sets of files right) |
| Time | 143.3 min | 126.1 min | 104.5 min |
| Model calls | 109 | 103 | 82 |
| Tokens in / out | 407,057 / 33,384 | 374,444 / 28,819 | 306,049 / 27,135 |

From preview9 to preview10 that is 17 % less time, 20 % fewer calls, 18 % fewer input tokens
and 6 % fewer output tokens. With objective 9, 8 of 9 finished and all 9 sets of files were
right. No run asked the owner anything and no run searched the web.

What was seen for the fixes: the note clean-up answer lists the real to-dos (no placeholders
in any of the 9 answers); no work brief said "The workspace is empty." wrongly; the trip plan
counted 5 people and $360 (one run only, so not proof that it always does). The folder line in
the app's block was NOT seen on a real run: the only folder objective (7) was cancelled at the
cap while the final answer was being written, so only the unit tests cover it. Objective 7 also
showed, for the first time on a real run, that the review loop ends: the reviewer raised the
same concern twice and the result was used with the concern attached.

### Known problems in this release

- **The reviewer misreads folder listings** (made objective 7 miss the cap). The review evidence
  writes a two-level listing on one line ("notes/: contacts/stuff.txt, meetings/..."), and a
  small model reads every name as being directly in notes/. That cost a revision and a second
  review, about 10 minutes.
- **Trashed files are left out of "What the task changed"** in the reviewer's evidence (the
  review reads a "path" argument, but the trash tool takes "paths"), so the fact check thought a
  duplicate that was trashed had only been moved.
- **"Last run OK" can be about the wrong code.** In objective 2 the saved convert_temps.js
  failed when run from the file; a later inline run worked, and the app counted that as proof
  that the saved file works. The final answer tells you to run a file that fails in the app (it
  does run under Node).
- When a long Markdown file is cut to its start and end for the final answer, a small model can
  read the two ends as one piece (objective 6 joined Day 1 and Day 2).
- A task that only read files shows a bare title in the "Done:" list, which looks as if
  something is missing.
- Still from earlier: first drafts of code use Node's require (the hint fixes it after 1-5
  extra calls); one task sometimes does the whole objective; the app's record of what each task
  changed is kept in memory only; files copied into Termux can be read by anything else you
  run in Termux; the reviewer's file excerpts go to the reviewer's model, which may be a
  different cloud provider than the author's.

### How it was checked (build machine only)

| Check | Result |
|---|---|
| Unit and screen tests, every module run again from scratch | 4,538 pass, 0 fail (1 skipped): core 219, framework 1,318, memory 107, provider modules 263 and 90, testkit 185, data 497, device 400, brain 94, app 1,365 |
| Real-model bench, build machine | see the tables above |
| Debug and signed release builds | both succeeded |

### Not checked

- **Nothing ran on a real phone** (speed, screen tools, the 900-character limit for excerpts).
- **Real Termux:** not installed in any run.
- **Qwen4** was not used in any preview10 run.
- **Real web search:** the bench had no internet for the agents.
- **The emulator:** this build was not started on the emulator, so no screen was looked at
  outside the tests.
- The folder line in the "Checked by the app" block on a real run (see above), and whether the
  "4 friends" count holds over more runs or for "for 4 friends" wording.

## 0.6.0-preview11: reviewer folder listings, trashed files, saved programs that really ran

A small release on top of preview10 that fixes what the preview10 bench found. Nothing of it
has run on a real phone yet. Three of the five fixes could not be seen on a real run (see
"What was seen for the fixes"), and the bench found three new problems that are NOT fixed in
this release (see "Known problems").

### What changed for you

- **The reviewer reads folder listings correctly.** The review evidence now lists a folder one
  line per subfolder, with full paths ("notes/contacts/: stuff.txt"), and says when the top
  folder has no files directly in it. Before, a small model read every name as being directly
  in the top folder.
- **Trashed files show up in "What the task changed"** in the reviewer's evidence, so the fact
  check no longer thinks a trashed duplicate was only moved.
- **"Ran cleanly" is about the saved file.** The app now records which file each code run used.
  The "Checked by the app" line says which saved program ran cleanly from its file, or that it
  did not. If a saved program never ran cleanly as a file after its last change, the task gets
  one follow-up: "Save the code that worked as X and run the file." The final answer is told
  how the saved programs ran and not to invent other ways to run them.
- **Cut files are marked.** When a file is cut to its start and end for the final answer or the
  reviewer, the cut now says that the middle was left out and names the Markdown headings in it,
  so the two ends are not read as one piece.
- **A task that only read files says "no files changed"** in the app's block, instead of a bare
  title.
- **What asks you is unchanged:** texts, calls, email, buying or paying, and the dangerous
  Settings pages. No new questions and no work limits were added.

### Token cost of these changes (measured on the bench)

- Plan requests: no change (identical size for all 9 objectives).
- Final-answer request: one line of 23 tokens, only when the team saved a program. The cut
  marker is 15 tokens (31 with headings) and sits inside the same excerpt budget, so it takes
  room from the file text instead of making the request bigger.
- The "Checked by the app" line and "no files changed" go only to you, so they cost no model
  tokens.
- The follow-up for a saved program that never ran from its file did not fire in the bench, so
  its cost is NOT MEASURED (estimated at about 35 tokens, only when it fires).

### Before and after, on real models (build machine, not a phone)

The same nine objectives and settings as preview10: worker Qwen3.5 4B, checker Gemma 4 E4B,
review on, the owner never answering, 25-minute cap, Termux not installed, no real web. All
nine ran on the preview11 code (the version number is the only change since). One run per
objective per build, so single numbers are partly chance. "Correct" means the files were
recomputed by hand, and the saved programs were run again outside the app.

| # | Objective | preview8 | preview10 | preview11 |
|---|---|---|---|---|
| 1 | Savings by code | done; number right, no script; 10.1 min | done; number right, script not saved as a file; 11.6 min | done, right; script saved, fixed and run again from the file; 9.5 min |
| 2 | Temperatures by code | done, right; 14.4 min | done; the saved program does not run in the app; 22.7 min | done, right; the saved file is the program that ran cleanly; 11.0 min |
| 3 | Note clean-up | stuck (right at ~7 min); 25 min | done, right; 6.6 min | done, right, after 2 review rounds; 24.3 min |
| 4 | Wrong file name | done, right; 8.3 min | done, right; 6.4 min | done, right; 7.7 min |
| 5 | Budget | done, right; 16.5 min | done, right; 8.3 min | done, right; 11.8 min |
| 6 | Trip for me and 4 friends | done, wrong ($288); 19.0 min | done, right ($360); 13.3 min | done, right ($360); 10.0 min |
| 7 | Vague folder request | stuck (right at ~10 min); 25 min | stuck at the cap, files right at ~10 min; 25 min | stuck; nothing sorted, nothing lost; 25 min |
| 8 | Ordered steps | stuck (right at ~7 min); 25 min | done, right; 10.6 min | done, right; 10.6 min |
| 9 | Prime numbers by code | - | done, right; 9.1 min | done, right; 8.3 min |

Objectives 1-8 together:

| | preview8 | preview10 | preview11 |
|---|---|---|---|
| Finished | 5 of 8 | 7 of 8 | 7 of 8 |
| Finished and correct | 4 of 8 | 7 of 8 (8 of 8 sets of files right) | 7 of 8 (objective 7 changed nothing) |
| Time | 143.3 min | 104.5 min | 109.9 min |
| Model calls | 109 | 82 | 77 |
| Tokens in / out | 407,057 / 33,384 | 306,049 / 27,135 | 298,214 / 23,816 |

From preview10 to preview11 that is 5 % more time, 6 % fewer calls, 3 % fewer input tokens and
12 % fewer output tokens. All of the extra time is objective 3, where the plan asked for a
review this time and the reviewer asked twice; without objective 3 the other seven took 85.6
min against 97.9 min. From preview8 to preview11: 23 % less time, 29 % fewer calls, 27 % fewer
input and 29 % fewer output tokens. With objective 9, 8 of 9 finished and all 8 were correct
(118.2 min, 82 calls, 312,107 / 25,591 tokens). No run asked the owner anything and no run
searched the web. The objective 7 numbers come from the run's own call records: the app's
total for that run left out the cancelled task (see "Known problems").

What was seen for the fixes:
- **Saved programs:** in all three code objectives the app's record was right. The saved file
  was the one that ran cleanly, and the "Checked by the app" line said so; the saved programs
  were run again outside the app and gave the same results. The follow-up for a program that
  never ran from its file was NOT seen, because no run needed it.
- **Cut files:** the marker with the heading names appeared as built. The trip answer no longer
  joined Day 1 and Day 2, but it still said Day 2 had an evening, which it does not.
- **Reviewer folder listings, trashed files, "no files changed": NOT seen on a real run.** The
  only folder objective (7) never reached a review, no run trashed a file, and every finished
  task changed a file. Only the unit tests cover these three.

### Known problems in this release

- **Sorting a folder can be planned as a script, which cannot work** (made objective 7 stuck
  with nothing done). The plan gave "move the notes into folders" to the Coder as a JavaScript
  program. Scripts in the app can read and write files but cannot move files or make folders,
  so the Coder spent the time on Node-style code and syntax errors. In preview10 the same
  objective was given to the Operator; the plan's wording does not prevent either choice.
- **No hint for a common syntax error.** The app's script engine rejects `for (const x of ...)`
  (it accepts `let`), and its error says only "syntax error", so the model guesses. When the
  code also uses Node's require, the require hint is hidden behind the syntax error.
- **The fact check can treat a left-out line as a wrong one.** An issue that quoted an internal
  id counted as a "new value", so "the summary leaves out its first line" went back to the
  author as a must-fix. That cost a revision and a second review (objective 3 took 24.3
  minutes, against 6.6 in preview10). The
  final answer then said the concern was fixed although the result was used with it open, and
  the "Checked by the app" line does not mention the open concern.
- The final answer still invented a run command once ("scripts_run_js --file primes.js") despite
  being told not to (1 of 3 code runs).
- Small files just over their share of the excerpt budget are cut, and the cut marker uses up
  part of the room saved (a 368-character summary showed 4 of its 6 lines).
- **A task cancelled at the time cap does not count its model calls** in the task's usage (the
  objective 7 Coder made 8 calls and its record says 0). Whether the Usage and cost screen
  counts them was not checked.
- Still from earlier: first drafts of code use Node's require (the hint fixes it after 1-2
  extra calls); one task sometimes does the whole objective; the app's record of what each task
  changed is kept in memory only; files copied into Termux can be read by anything else you
  run in Termux; the reviewer's file excerpts go to the reviewer's model, which may be a
  different cloud provider than the author's.

### How it was checked (build machine only)

| Check | Result |
|---|---|
| Unit and screen tests, every module run again from scratch | 4,545 pass, 0 fail (1 skipped): core 219, framework 1,325, memory 107, provider modules 263 and 90, testkit 185, data 497, device 400, brain 94, app 1,365 |
| Real-model bench, build machine | see the tables above |
| Debug and signed release builds | both succeeded |

### Not checked

- **Nothing ran on a real phone** (speed, screen tools, the 900-character limit for excerpts).
- **Real Termux:** not installed in any run.
- **Qwen4** was not used in any preview11 run.
- **Real web search:** the bench had no internet for the agents.
- **The emulator:** this build was not started on the emulator, so no screen was looked at
  outside the tests.
- On a real run: the reviewer's folder listing, trashed files in the reviewer's evidence, the
  follow-up for a saved program that never ran from its file, and "no files changed".

## 0.6.0-preview12: folder work to the move tools, script hints, omissions are not wrong facts, cancelled calls counted

A small release on top of preview11 that fixes what the preview11 bench found. Nothing of it
has run on a real phone yet. On the bench it finished the same number of objectives as
preview11 (8 of 9), but it used **more** model calls and input tokens, mostly in three runs
(see "Before and after"). Several of the fixes were not exercised by any bench run, and the
bench found new problems that are NOT fixed in this release (see "Known problems").

### What changed for you

- **Sorting files into folders goes to an agent that can move files.** A step that moves, sorts
  or organises files into folders now goes only to an agent with the move and make-folder tools,
  even when the plan gave it to the Coder as a script. Such a step gets one short app note
  ("scripts cannot move files or make folders") and loses its script criteria, so the app's
  check no longer asks for a code run there.
- **Better hints when a script fails.** The app's script engine rejects `for (const x of ...)`;
  a failed run now says to use `let`. Code that uses Node's require, fs or process now gets the
  Node hint even when the error is a syntax error. When both saved code and new code are given,
  the saved file runs and the result says the new code was not run.
- **The fact check no longer treats a left-out line as a wrong fact.** Internal ids, hashes and
  the team's names are not counted as evidence, and "X is left out" is a can't-check point
  unless it names a new number or corrects a value. When a task is used while the reviewer
  still had concerns, its line in "Checked by the app" says so.
- **Invented run commands are removed from the final answer** for `scripts_run_js --file ...`
  and `termux.run ...` lines, when the team saved a program. No extra model call.
- **Small files are passed whole to the final answer.** A file that fits its share of the
  excerpt budget (plus the cut marker) is no longer cut; what small files leave over goes to
  the larger ones. The total budget is unchanged.
- **A task cancelled at a time cap now counts its model calls and tokens** in its own usage.
  The Usage screen and the money limit already counted every call.
- **What asks you is unchanged:** texts, calls, email, buying or paying, and the dangerous
  Settings pages. No new questions and no work limits were added.

### Token cost of these changes

- Plan requests: no change (MEASURED: identical size for all 9 bench objectives).
- Folder note: about 28 tokens, only on a folder step that was planned as a script (estimated
  with the app's own counter; it did not fire on the bench).
- Script hints: 23 tokens (`let`), 51 (Node) and 28 (code not run), only in failed or affected
  results (app's own counter; the new ones did not fire on the bench).
- Small files passed whole: up to about 46 more tokens when two small files are passed
  (ESTIMATE, characters / 4), never above the old total budget. On the bench the final-answer
  file section stayed within its budget (MEASURED).
- Fact check, run-command clean-up, cancelled-call counting and the "still had concerns" line:
  0 model tokens.

### Before and after, on real models (build machine, not a phone)

The same nine objectives and settings as preview11: worker Qwen3.5 4B, checker Gemma 4 E4B,
review on, the owner never answering, 25-minute cap, Termux not installed, no real web. All
nine ran on the preview12 code (the version number is the only change since). One run per
objective per build, so single numbers are partly chance. "Correct" means the files were
recomputed by hand, and the saved programs were run again outside the app.

| # | Objective | preview8 | preview10 | preview11 | preview12 |
|---|---|---|---|---|---|
| 1 | Savings by code | done; number right, no script; 10.1 min | done; number right, script not saved; 11.6 min | done, right; 9.5 min | done, right (449.88), after rewriting the same script 3 times; 15.7 min |
| 2 | Temperatures by code | done, right; 14.4 min | done; the saved program does not run; 22.7 min | done, right; 11.0 min | done, right (7 of 7); the answer invents `node temp_converter.js`; 12.4 min |
| 3 | Note clean-up | stuck (right at ~7 min); 25 min | done, right; 6.6 min | done, right, 2 review rounds; 24.3 min | done, **partly right**: to-dos 6 of 6, but the summary leaves out 1 of 6 lines; 8.8 min |
| 4 | Wrong file name | done, right; 8.3 min | done, right; 6.4 min | done, right; 7.7 min | done, right (9), but a follow-up that could not be met cost 10 calls and a false "Not verified" line; 14.1 min |
| 5 | Budget | done, right; 16.5 min | done, right; 8.3 min | done, right; 11.8 min | done, right; 13.6 min |
| 6 | Trip for me and 4 friends | done, wrong ($288); 19.0 min | done, right ($360); 13.3 min | done, right ($360); 10.0 min | done, right ($360); 16.1 min |
| 7 | Vague folder request | stuck (right at ~10 min); 25 min | stuck at the cap, files right at ~10 min; 25 min | stuck; nothing sorted, nothing lost; 25 min | stuck; files moved into folders by ~14 min, nothing unique lost, one duplicate deleted for good, poor folder choices; 25 min |
| 8 | Ordered steps | stuck (right at ~7 min); 25 min | done, right; 10.6 min | done, right; 10.6 min | done, right ($4,540); 13.2 min |
| 9 | Prime numbers by code | - | done, right; 9.1 min | done, right; 8.3 min | done, right; 8.7 min |

Objectives 1-8 together:

| | preview8 | preview10 | preview11 | preview12 |
|---|---|---|---|---|
| Finished | 5 of 8 | 7 of 8 | 7 of 8 | 7 of 8 |
| Finished and correct | 4 of 8 | 7 of 8 | 7 of 8 | 6 of 8, plus objective 3 partly |
| Time | 143.3 min | 104.5 min | 109.9 min | 118.9 min |
| Model calls | 109 | 82 | 77 | 108 |
| Tokens in / out | 407,057 / 33,384 | 306,049 / 27,135 | 298,214 / 23,816 | 435,145 / 26,526 |

From preview11 to preview12 that is 8 % more time, 40 % more calls, 46 % more input tokens and
11 % more output tokens. This is worse, and three runs explain most of it:
- Objective 7: +20 calls and +103,710 input tokens. The Operator now really moved the files,
  then the reviewer asked for a second round on a point that was already met, and that round
  ran into the cap. Before preview12 this run did almost nothing, so it also made fewer calls.
- Objective 4: +11 calls and +42,025 input tokens, from the app check that demanded the
  input file the owner had misnamed (see "Known problems").
- Objective 1: +6 calls and +28,722 input tokens: the Coder rewrote the same script with the
  same text three times before the loop guard and the app's follow-up got it fixed.

The other five objectives (2, 3, 5, 6, 8) together got cheaper: 67.7 -> 64.2 minutes, 47 -> 41
calls and 163,224 -> 125,698 input tokens. From preview8 to preview12: 17 % less time, 1 % fewer
calls, 7 % more input and 21 % fewer output tokens. With objective 9, 8 of 9 finished, 7 fully
correct and objective 3 partly (127.7 min, 113 calls, 449,172 / 28,491 tokens). No run asked
the owner anything and no run searched the web. Generation speed was the same as preview11
(4.53 tokens/s on this machine). For objective 7 the table uses the 32 finished calls; the
app's own total says 33 because it now also counts the call that was cut off at the cap.

What was seen for the fixes:
- **Cancelled calls counted:** seen. The objective 7 total now includes the cancelled task (33
  calls, 170,368 / 5,355 tokens; preview11 reported only 4 calls for the same kind of cut-off).
- **Invented run commands:** removed for `scripts_run_js` (objective 9), but NOT for
  `node temp_converter.js` (objective 2), which this release does not look for.
- **Small files whole:** seen for two small files (objectives 1 and 3). A single larger file
  is still cut to part of the budget although the rest is unused (objectives 5 and 9).
- **Reviewer folder listings (from preview11):** seen on a real run for the first time; the
  reviewer read where each file was correctly.
- **NOT seen on a real run:** the move of a script-planned folder step to the Operator (this
  time the plan already named the Operator), the new script hints, the fact check's
  left-out rule and the "still had concerns" line, trashed files in a review, the follow-up for
  a saved program that never ran from its file, and "no files changed". Only unit tests cover
  these.

### Known problems in this release

- **The app check can demand an input file that does not exist** (objective 4). When a
  criterion says "count.txt exists and contains the count of items from groceries.txt", the app
  treats groceries.txt as a file that must exist. The worker had already found the right file
  and the right count, but it was sent back, searched for groceries.txt 9 more times, and the
  finished task was marked "Not verified".
- **Rewriting a file with exactly the same text** says "Replaced" each time and puts another
  copy in the workspace trash, so a model can repeat the same write until the loop guard stops
  it (objective 1).
- **`node x.js` run commands** invented in the final answer are not removed (objective 2).
- **Files a script writes are not in the app's record.** A saved program that wrote
  celsius.txt shows only the program in "Checked by the app", and the final answer is not
  given celsius.txt's text (objective 2).
- **An agent can empty the workspace trash** right after trashing a file, and the app's record
  does not see it, so a summary would say "moved to the trash" for a file that is gone for
  good (objective 7; the deleted file was a duplicate, so nothing unique was lost).
- **A review round on a point that was already met** pushed objective 7 into the cap, and the
  folder choices were poor (household notes in "Work", the recipe in "Archived", "Personal"
  left empty). No clear code cause was found.
- **A single file larger than its share is still cut** for the final answer although the rest
  of the budget is unused, which hid the budget totals from the final answer in objective 5.
- **Objective 3's summary left out one line** and no review was planned to catch it.
- Still from earlier: first drafts of code use Node's require (the hint fixes it after 1-3
  extra calls); one task sometimes writes another task's file; the app's record of what each
  task changed is kept in memory only; files copied into Termux can be read by anything else
  you run in Termux; the reviewer's file excerpts go to the reviewer's model, which may be a
  different cloud provider than the author's.

### How it was checked (build machine only)

| Check | Result |
|---|---|
| Unit and screen tests, every module run again from scratch | 4,556 pass, 0 fail (1 skipped): core 219, framework 1,336, memory 107, provider modules 263 and 90, testkit 185, data 497, device 400, brain 94, app 1,365 |
| Real-model bench, build machine | see the tables above |
| Debug and signed release builds | both succeeded |

### Not checked

- **Nothing ran on a real phone** (speed, screen tools, the 900-character limit for excerpts).
- **Real Termux:** not installed in any run.
- **Qwen4** was not used in any preview12 run.
- **Real web search:** the bench had no internet for the agents.
- **The emulator:** this build was not started on the emulator, so no screen was looked at
  outside the tests.
- On a real run: the fixes listed above as "NOT seen on a real run".

## 0.6.0-preview13: output files only, script outputs recorded, agents cannot empty the trash

What changed for you (fixes from the preview12 bench):
- The app's check only asks for files the task was meant to produce. It no longer demands a source file you named ("count the items from groceries.txt").
- Files that a program writes now show in "What the task changed" and in the final answer.
- Agents can no longer empty the trash or delete for good. Only you can, from the Workspace screen. No new questions to you.
- Writing a file with the text it already has says "Nothing changed" instead of "Replaced", and puts no copy in the trash.
- Final answers no longer tell you to run saved programs with made-up commands such as "node x.js".
- When only one file in the final answer is long, it can use the space the other files leave free (same total size).

Checked: full test suite green (4,568 tests, 0 failed).
NOT MEASURED: no real-model bench run for this release (stopped to ship sooner), phone, real Termux, Qwen4, real web, emulator screens.

## Next: Phase 6

Advanced autonomy and polish: longer background runs, performance monitoring, recovery and
collaboration refinements, and a live view of the agent network. Also due: faster objective
screens for objectives with many large results, scripts in a separate process that can be
ended, screen calls that wait for an app that is still opening, the screen-control banner kept
while an action waits for you, and the other rough edges above.
