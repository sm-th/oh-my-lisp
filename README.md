# OML

Executable memory for AI agents. An OML store is a directory of plain
files: EDN maps are objects, Markdown files are notes. Agents read and write
it with Clojure, evaluated in a sandbox, through one MCP tool, `eval`. Types,
their checks and saved queries are objects too, so agents extend the data
model and change how the store behaves while it runs, with no new server
release. Nothing is edited in place: a correction is a new object that
replaces the old one, and the old one stays in the history. In a store
shared by several agents, each write is a Git commit by the agent that made
it.

Site: <https://oml.sh>

Status: a working prototype for one machine. It is not a security boundary:
an agent that can read the store's files directly can read every group.

## Requirements

[Babashka](https://babashka.org) (tested with 1.13) and Git. With Nix,
`nix develop` gives both.

## A store

```
<store>/wiki/<kind>/<name>.clj   one EDN map {:id :<kind>/<name> :kind :<kind> ...}
<store>/<path>.md                a note {:id :note/<path, / as -> :kind :note :path :title :text}
```

Files are read as data and never evaluated. A reference is a qualified
keyword among an object's values whose namespace is a kind in the store,
such as `:task/landing`. A correction is an object whose `:replaces` names
one ID or a vector of IDs; it leaves the current view, the old one stays in
the history. Two corrections of one object, neither replacing the other,
are reported as unresolved. Problems (an unreadable file, two files for one
ID, a reference to nothing) are reported, never skipped.

## Query a store from the shell

Each call is a fresh process that reads the files afresh:

```sh
bb oml:eval STORE '(map :id (current))'
echo '(problems)' | bb oml:eval STORE
```

The code has `clojure.core`, `clojure.string`, `clojure.set` and
`clojure.walk`, but no files, processes, network or Java. The store is
reached only through these functions:

| Function | Returns |
|---|---|
| `(objects)` | every object, sorted by `:id` |
| `(object id)` | one object, or nil |
| `(backlinks id)` | the objects that refer to `id` |
| `(current)` | the objects nothing replaces |
| `(replaced-by id)` | the IDs of the objects replacing `id` |
| `(history id)` | `{:thread [object] :current [id] :unresolved bool}` |
| `(unresolved)` | threads with competing current objects |
| `(problems)` | what was wrong when the store was read |
| `(create! map)` | appends an object and returns it; never overwrites |

## One agent: MCP on stdio

```sh
bb --config /path/to/oml/bb.edn oml:mcp STORE
```

serves the store as the MCP tool `eval` on stdio, with full access. Add that
command to an MCP client as a stdio server.

## Several agents: groups and the HTTP service

A shared store is a Git repository whose top-level directories are groups,
each a store in the layout above. Groups do not refer to each other. An
agent's account says which groups it may read and write; it sees the union
of the groups it may read, and each object it creates is a Git commit
authored by it.

```sh
bb oml:serve STORE [PORT]       # http://127.0.0.1:PORT/mcp, default port 7777
bb oml:connect STORE NAME --read G,.. --write G,.. [--dir DIR] [--port PORT]
```

`oml:connect` creates the account in the group `admin` as an object of kind
`:agent` that keeps only the hash of a new token, and writes the token into
`DIR/.omp/mcp.json`, the MCP configuration of the omp agent harness. Keep
`.omp/` out of Git. Connecting an agent again replaces its account, so the
old token stops working; to revoke an agent, create an object that replaces
its account and has `:revoked true`.

An agent connected this way also has `(whoami)`, `(group-of id)`,
`(changes [n])` (the latest commits to its groups) and `(create! map group)`.
When it connects, it is told the current `:convention` objects of its groups,
so rules for agents are objects in the store too.

The service listens only on 127.0.0.1 and runs one call at a time; a call
is killed after 20 seconds.

### Running it as a service

Keep `bb --config <checkout>/bb.edn oml:serve <store> <port>` running under
your service manager (launchd, systemd). Each `eval` runs the code in
`<checkout>/src` in a fresh process, so a change there takes effect at once:
run the service from a checkout you do not edit, and move it only to a
tested commit.

## Types

A kind may have a type, an object of kind `:type` naming the fields an
object of that kind must and may have:

```clojure
{:id :type/statement :kind :type :for :statement
 :required {:said-by :string :quote :string :session [:ref :session]}
 :optional {:about [:or :id [:many :id]]}}
```

`create!` refuses an object that lacks a required field or has a field of
the wrong shape, and writes nothing; an object that fits is stamped with
`:type`. A shape is data (`:string`, `:keyword`, `:id`, `[:ref k ..]`,
`[:many s]`, `[:or s ..]`, `[:one-of v ..]`) or `[:fn form]`, a function
written as EDN and run in a sandbox with `clojure.core` only. A new version
of a type is a `:type` object that replaces the old one; objects made by an
older version stay as written. See `src/oml/types.clj`.

## Development

```sh
bb test       # store and service tests, including the demo below
bb oml:demo   # a synthetic correction case, expected against actual
bb site       # build the static website in site/_site
```

Open `site/_site/index.html` directly to preview the site. The build uses
local files only and does not read a store or publish anything.

## License

Apache License 2.0; see `LICENSE` and `NOTICE`.
