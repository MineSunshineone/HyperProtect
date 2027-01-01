# Permissions

Permissions defined in `plugin.yml`.

## Base Permissions

| Permission | Default | Grants |
| :--- | :--- | :--- |
| `hyperprotect.*` | `op` | All HyperProtect / CoreProtect actions and commands (inherits `coreprotect.*`) |
| `coreprotect.*` | `op` | All commands and lookup sub-permissions (except `coreprotect.give`) |
| `coreprotect.inspect` | `op` | `/hp inspect` |
| `coreprotect.lookup` | `op` | `/hp lookup` and all `coreprotect.lookup.*` child permissions |
| `coreprotect.rollback` | `op` | `/hp rollback`, apply its preview, or undo a restore |
| `coreprotect.restore` | `op` | `/hp restore`, apply its preview, or undo a rollback |
| `coreprotect.teleport` | `op` | `/hp teleport` |
| `coreprotect.help` | `op` | `/hp help` |
| `coreprotect.purge` | `op` | `/hp purge` |
| `coreprotect.reload` | `op` | `/hp reload` |
| `coreprotect.status` | `op` | `/hp status` |
| `coreprotect.consumer` | `op` | `/hp consumer` |
| `coreprotect.database` | `op` | `/hp database` (`check`, `optimize`, `progress`) |
| `coreprotect.migrate` | `op` | `/hp migrate` |
| `coreprotect.networking` | `op` | Networking API and `/hp network-debug` |
| `coreprotect.give` | `false` | `/hp give` |

Either rollback or restore permission allows `/hp cancel`. `/hp apply` checks the previewed action; `/hp undo` checks the reverse action.

## Lookup Child Permissions

All default to `op` (and are included in `coreprotect.lookup`). Negate individual nodes to restrict specific lookup types:

| Permission | Controls |
| :--- | :--- |
| `coreprotect.lookup.block` | Block history |
| `coreprotect.lookup.chat` | Chat messages |
| `coreprotect.lookup.click` | Player interactions |
| `coreprotect.lookup.command` | Executed commands |
| `coreprotect.lookup.container` | Container transactions |
| `coreprotect.lookup.inventory` | Inventory transactions |
| `coreprotect.lookup.item` | World item transactions |
| `coreprotect.lookup.kill` | Entity kills |
| `coreprotect.lookup.spawn` | Entity spawns |
| `coreprotect.lookup.near` | `/hp near` |
| `coreprotect.lookup.session` | Logins and logouts |
| `coreprotect.lookup.sign` | Sign text |
| `coreprotect.lookup.username` | Username changes |

## Command Access

| Permission | Default | Controls |
| :--- | :--- | :--- |
| `coreprotect.co` | `true` | Root command and all aliases, including `/core` and `/coreprotect` |
| `coreprotect.core` | `false` | Fallback `/core` label for inspector links; does not grant command access |
| `coreprotect.coreprotect` | `false` | Fallback `/coreprotect` label for inspector links; does not grant command access |
