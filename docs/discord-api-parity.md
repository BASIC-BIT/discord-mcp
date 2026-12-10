# Discord API coverage

This change brings the fork closer to the Discord app in Executor for day-to-day server work. Existing callers keep their tool names and message contracts. Every added write has its own tool grant in guild-scoped deployments.

| Workflow | Coverage |
| --- | --- |
| Messages and announcements | Text, embeds, components, uploads, replies, forwarding, and safe crosspost retry. Adds pins, reaction user lookup and clearing, bounded bulk deletes, poll results, voters, and closing. |
| Threads and forums | Existing forum creation, forum tags, active and archived public-thread discovery, and forum edits. Adds ordinary thread creation, public threads from messages, and thread membership. |
| Events | Existing series edits, recurrence, cover management, and cancellation. Adds single-event lookup and moves, restores, and attendee lookup for exceptions identified by original date. |
| Server management | Existing channels, roles, invitations, voice, and moderation. Adds paged members and audit logs, effective channel permissions, AutoMod, onboarding, welcome screen, vanity invite, and integration listing. |
| Media and voice | Existing attachments and emoji. Adds server sticker and soundboard management, default sound discovery, playback, and live Stage sessions. Sound playback requires a bot voice connection established by a voice client. |
| Webhooks and commands | Existing basic webhook posting, creation, and listing. Adds channel-verified webhook metadata, renames and deletion, and guild and global command CRUD for the authenticated bot's application. Global command tools require an unscoped deployment. |

The comparison uses Executor's 245-tool catalog. The fork gives equivalent ways to complete common bot tasks even when an operation maps to an existing tool with a different name. The remaining catalog includes OAuth2 user/account actions, interaction-token responses, OAuth-managed command permission overrides, commerce, partner SDKs, lobbies, organization-wide integrations and templates, and deprecated aliases. It also includes specialized actions such as cross-server sound playback and temporary voice status. The current addition keeps media uploads inline and bounded. Button clicks still require the handler for the bot application that owns the component.

For onboarding, send the fields you want to change. The MCP reads the current configuration and preserves the rest before making Discord’s replacement request. A supplied prompt or channel list replaces that complete list. The MCP translates option emojis into the fields Discord expects for an update. Vanity invite, audit log, and member roster reads require explicit grants in guild-scoped deployments.

Large unpaginated reads can return a `truncated` marker and a text preview. A successful write with an oversized response returns `writeAccepted` with the marker.

Discord permissions, bot installation, gateway state, feature eligibility, and channel type still apply. Scheduled event exceptions are present in Discord's preview spec and may need private provider verification before enabling the new write tools for staff.

## Consolidated tools and compatibility

The default unscoped catalog exposes 143 tools. The old names below remain available when explicitly listed in `DISCORD_MCP_ALLOWED_TOOLS`. Replace legacy grants only where the deployment should have access to the full replacement tool.

| Current tool | Replaces |
| --- | --- |
| `list_channels` | `find_channel`, `find_category`, `list_channels_in_category`, `list_forum_channels`. Filter by `name`, `type`, or `categoryId`. |
| `get_channel_info` | `get_forum_channel_info`, `list_forum_tags`. Forum responses include settings and tags. |
| `get_channel_permissions` | `get_channel_member_permissions`, `get_channel_role_permissions`. Supply exactly one of `userId` and `roleId`. |
| `list_guild_scheduled_events` | `get_guild_scheduled_event`. Supply `eventId` alone for details or add `from` and `to` for the occurrence view. |
| `set_message_pin` | `pin_message`, `unpin_message`. Supply `pinned: true` or `pinned: false`. Grant this tool only if the caller should do both. |

## Implementation and verification

Use typed JDA operations where available. For other operations, compile fixed Discord routes through the same JDA request and rate-limit stack. All new writes stay individually grantable. Validate channel and role references inside guild-configuration bodies before making requests.

Verify each new tool's declared arguments through the access-policy inventory. Exercise current paths, bounded pagination, same-guild checks, and occurrence retry behavior using the offline Discord transport. Run the full suite, publish one fork PR, and refresh checks and reviews against the current head until merge-ready.

References

- [Discord OpenAPI spec](https://github.com/discord/discord-api-spec)
- [Pinned preview spec for the occurrence attendee route](https://github.com/discord/discord-api-spec/blob/654230017d4f5ee3e6a59a769ffc40cf61001e3f/specs/openapi_preview.json). Find `list_guild_scheduled_event_exception_users` for the path under the event and occurrence IDs.
- [Discord API reference](https://docs.discord.com/developers/reference)
