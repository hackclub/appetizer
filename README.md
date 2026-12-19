# Appetizer

> Originally created by [Fantamomo](https://github.com/Fantamomo) as [app-approver](https://github.com/Fantamomo/app-approver).

This is the repo for `Appetizer`, a bot that is used in the [Hack Club Slack](https://hackclub.slack.com) to manage app installation requests.
In Slack it is called **App Approver**.

## Why do we need this?

So that not everyone can install apps with every scope. Some of them can be badly abused (e.g. `links:read` or `users:read.email`).

But Slack has rules for that!  
That is correct, but those rules only check scopes, and we do more than that, e.g.:  
Allow some scopes only for verified users, and show give the team more infos about apps than Slack does.
It also allows none-admin users to manage app installation requests.

## How it works

Lets find out what happens when a request is made:

1. You press the `Request to install` button on an app
2. Slack sends us an event that tells us that you want to install an app
3. Now we check the app:
   - We use the infos that we get from the event (scopes, ...)
   - But we also use undocumented APIs to get more information about it (slash commands, shortcuts, collaborators, ...)
4. Then we check you (are you verified, did you request this app before, ...)
5. After we collected everything, we pass it to the decision engine, which goes through these rules:
   1. **Restricted app**: the request is <u>denied</u>
   2. **Installation for the whole org**: the request is <u>denied</u>
   3. **Denied before** with the same scopes: the request is <u>denied</u> (to avoid spam)
   4. **Slash command already in use** by another app: the request is <u>denied</u>
   5. **Scopes approved before**: if all restricted scopes were already approved for you, the request is <u>approved</u>
   6. **Blocked scopes**: the request is <u>denied</u>
   7. **Scopes that need a review**: the request goes to <u>manual review</u>
   8. **Unverified user** with scopes that are not allowed for unverified users: the request is <u>denied</u>
   9. Otherwise the request is <u>approved</u>, except the app is **protected**, then an admin has to review it
6. Every request gets a thread in the review channel, also the ones that were decided automatically. There the team can see everything and override the decision.
7. You get a DM with the result, and why. If the review is only needed because of some optional scopes, you get a button to continue without them, and the rest is approved directly.

> The exact rules (including user rules and protected apps) are in [`DecisionEngine.kt`](src/decision/DecisionEngine.kt), the comment at the top explains all of them.

### Denied is not really denied

When the system denies a request, we don't tell Slack. On Slack's side it is still pending.

This is because of how Slack works: if we deny it on Slack, the team can't approve it anymore, so they can't override the decision.

> Technically they could still approve it. But that approves the app as it is now, not what the user requested.
> If the app changed in the meantime (e.g. new scopes), we would approve something nobody reviewed.

But a user can't send a new request while they still have a pending one. So there is a **Withdraw** button that cancels the request on Slack's side.
And there is a **Request Manual Review** button, if you think the bot got it wrong (which just marks it as pending on our side).

### Restricting

The team can restrict an app. Slack then blocks new requests for it, but only until the app changes its scopes.
After that, Slack allows new requests again.

We have two types of restrictions:

- **Permanent** (the default): we deny every new request of the app, also when the scopes changed
- **Scope-based**: we only do what Slack does, so the app can be requested again after a scope change

> Only use this if necessary. You can undo it later, this clears the decision on Slack's side too.

Admins can also **protect** an app. A protected app can't be restricted or uninstalled by anyone, and only admins can approve it.

## Installation

You need a **Slack Enterprise Org** (or a developer sandbox) and you need to be an org admin/owner.

1. Create a new Slack app with the [`manifest.json`](manifest.json)
2. Set the **Request URL** of events, commands and interactivity to `https://<your-domain>/slack/events`. All three need to point to this URL, otherwise parts of the bot will not work (or you could just use socket mode, but this is only for testing purpose).
3. Install the app to the **org**, not to a single workspace. We recommend using a separate admin account for this, so that all actions are done by this account and not by you (e.g. approving, denying).
4. Start the bot. On the first run it creates a `config.properties` with all options.

### With Docker Compose

```bash
cp .env.example .env   # fill in your tokens
docker compose up -d
```

This starts the bot and a PostgreSQL database.

### Configuration

Every option can be set in `config.properties` or as an environment variable. The config file that is read can be set with `CONFIG_FILE_PATH`.

| Environment Variable            | Description                                                     | Required | Default                                      |
|---------------------------------|-----------------------------------------------------------------|----------|----------------------------------------------|
| `SLACK_BOT_TOKEN`               | The bot token (`xoxb-`)                                         | Yes      | -                                            |
| `SLACK_USER_TOKEN`              | The user token (`xoxp-`) of the admin account                   | Yes      | -                                            |
| `SLACK_CHANNEL_REVIEW`          | The channel where the team reviews requests                     | Yes      | -                                            |
| `SLACK_CHANNEL_LOG`             | The (public) channel where all requests are logged                | Yes      | -                                            |
| `SIGNING_SECRET`                | To verify that requests are from Slack                          | No       | -                                            |
| `ADMIN_USERS`                   | Comma separated user ids that can use the command               | No       | -                                            |
| `SLACK_CLIENT_ENTERPRISE_TOKEN` | Client token (`xoxc-`) of the org, see below                    | No       | -                                            |
| `SLACK_CLIENT_WORKSPACE_TOKEN`  | Client token (`xoxc-`) of the workspace, see below              | No       | -                                            |
| `SLACK_SESSION_COOKIE`          | The `d` cookie (`xoxd-`) that belongs to the client tokens      | No       | -                                            |
| `SLACK_SLASH_COMMAND`           | Must be the same as in the manifest                             | No       | `/app-approver`                              |
| `ALLOW_APPROVING_OWN`           | Whether team members can approve their own requests             | No       | `true`                                       |
| `POSTGRES_URL`                  | The R2DBC URL of the database                                   | No       | `r2dbc:postgresql://localhost:5432/postgres` |
| `POSTGRES_USER`                 | The database user                                               | No       | `postgres`                                   |
| `POSTGRES_PASSWORD`             | The database password                                           | No       | `postgres`                                   |
| `SERVER_PORT`                   | The port of the HTTP server                                     | No       | `80`                                         |
| `LOG_LEVEL`                     | `DEBUG` for more logs                                           | No       | `INFO`                                       |

> If **any** environment variable is set, the bot does **not** create `config.properties` (but it is still read).

**Client tokens**: some infos about apps are only available through the undocumented APIs of the Slack web client.
For those we need the client tokens and the `d` cookie of an account (it does not need to be admin). You can find them in your browser when you are logged in to Slack.
In an Enterprise Org there are two of them, one for the full enterprise org and one for every single workspace (the bot currently only supports one workspace).
The bot also works without them, but it knows a lot less about the apps.

## Usage

### App Home

Open the App Home of the bot:

- **Everyone** sees their own requests (and the Scope Policy, if `scope_info_screen` is on)
- **Team members** see all pending requests and the last decisions
- **Admins** can manage the scope rules, user rules, protected apps and the team. There is also a System tab with memory, CPU and errors.

### Scope rules

Scope rules are managed in the App Home under `Admin`. A rule has a pattern (a scope like `links:read`, or more with a wildcard),
an action, and can be limited to verified or unverified users and to bot or user scopes:

- `Allow`: the scope is approved
- `Review`: the scope needs a manual review
- `Block`: the request is denied

Without a rule, a scope is allowed for verified users and denied for unverified ones.

There are also **user rules**, which only apply to one user and win over the scope rules.

### Commands

| Command                            | Who             | Description                                      |
|------------------------------------|-----------------|-----------------------------------------------------------------------|
| `/app-approver info <app>`         | Admins and team | Shows everything the bot knows about an app (and it knows a lot)      |
| `/app-approver command </command>` | Admins and team | Shows which app receives a slash command now, and all apps that registered it before (see below) |
| `/app-approver team`               | Admins          | Shows all team members                           |
| `/app-approver team add <user>`    | Admins          | Adds a user to the team                          |
| `/app-approver team remove <user>` | Admins          | Removes a user from the team                     |
| `/app-approver settings`           | Admins          | Shows and changes settings at runtime            |
| `/app-approver threads`            | Admins          | Lists open threads in the review channel         |
| `/app-approver user <user>`        | Admins          | Opens a modal with all apps a user requested, installed or authorized (see below) |
| `/app-approver anchor refresh`     | Admins          | Posts the anchor message in the review channel again |
| `/app-approver help`               | Admins          | Shows all commands                               |

`<app>` can be an app id, a bot id, a bot mention, a marketplace link or just the name of the app.
`<user>` can be a user id like `U0123456789` or a mention like `@user`.

`user <user>` opens a modal (like `info <app>`) with buttons for the installed / authorized apps, the requested apps and all requests,
and a menu that opens the info modal of any of the apps. It combines three sources: the requests in our database, the apps Slack says the user installed
(`admin.apps.installed.list` with `user_id`, asked when the command is used) and the apps the user authorized.
Slack can not list the authorizations of one user, but the marketplace page of every app lists the users who authorized it.
So the bot reads the page of every installed app in the background (one page every 2 seconds, every app again after 12 hours) and stores the result in the database (`app_authorization`).
With thousands of installed apps the first round takes hours, until then authorizations can be missing. After a restart it continues where it stopped. Installed and authorized apps need the client tokens.

`command </command>` opens a modal with the app that currently receives the command (or Slack itself for built-in commands),
the apps that owned it before (they removed it, were uninstalled or another app was installed later with the same command)
and the apps that only had it in an install request. It is based on the command index in the database (`app_commands`),
so commands that were removed before the bot started tracking them are not known.

### Settings

Some things can be changed at runtime with `/app-approver settings set <name> <value>`:

| Setting                   | Default | Description                                                                 |
|---------------------------|---------|-----------------------------------------------------------------------------|
| `alt_checking_enabled`    | `false` | Treats alt accounts of verified users as verified                           |
| `scope_info_screen`       | `false` | Shows the Scope Policy tab in the App Home                                  |
| `modal_uninstall_enabled` | `false` | Shows the Uninstall button in the info modal                                |
| `modal_restrict_enabled`  | `false` | Shows the Restrict button in the info modal                                 |
| `review_anchor`           | `false` | Keeps a message at the bottom of the review channel with all open requests and threads |
| `approvals_channel`       | -       | The channel where Slack posts the requests (e.g. `#slack-app-approvals`)    |
| `approvals_reactions`     | `true`  | Reacts to Slack's messages in the approvals channel with the outcome        |
| `approvals_actor_posts`   | `true`  | Posts who approved/denied a request in the thread of Slack's message        |

### When an app gets installed

After an app is installed, the bot checks it periodically again or if it is installed again (scopes, commands, links, ...).
If something changed since the review, it posts the differences in the thread of the request. For now it does nothing else, but it might uninstall the app in cases of sensitive changes.

## I want to see this in action!

Yeah sure, you can set it up yourself if you have an enterprise org or a developer sandbox. Or if you are a Hack Clubber, then [here](https://hackclub.slack.com/app_redirect?app=A0CD76JJKU6).

Or just look at these screenshots:

![review message](./images/review-message.png)  
The top level message in the review channel

![directly declined](./images/directly-declined.png)  
The message in the thread that explains the decision

![App Home Team Screen](images/app-home-team-screen.png)  
The App Home for team members

![My Requests](./images/my-requests.png)  
All the requests I have made

![Admin Home](./images/admin-home.png)  
The admin screen with the team and all scope rules