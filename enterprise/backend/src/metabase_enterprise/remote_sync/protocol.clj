(ns metabase-enterprise.remote-sync.protocol
  "The repository remote sync reads trees of files from, each named by its version, and, when it is [[writable?]],
  writes new ones to.")

(defprotocol Repository
  "A repository of trees of files: a git repository with a remote it fetches from and pushes to, or a folder on the
  server that it only reads."
  (has-version? [repo version]
    "Whether the tree of `version` is known, which it no longer is once a force push dropped it.")
  (file-ids [repo version]
    "The id of the content of each file of the tree of `version`, by path in tree order, the same id for the same
    content.")
  (read-blobs [repo ids]
    "The content of the file that each of `ids`, ids that [[file-ids]] gives, names, by id.")
  (fetch! [repo]
    "Fetches the branches of the remote, dropping those it no longer has.")
  (branches [repo]
    "The sorted names of the branches of the remote.")
  (default-branch [repo] [repo settings]
    "The name of the default branch of the repository's remote, or of the remote of `settings`, settings not saved
    yet; nil for a repository without branches.")
  (version [repo branch]
    "The version at the tip of `branch` as last fetched, or nil when there is no such branch.")
  (commit! [repo branch parent changes message] [repo branch parent changes message author]
    "Commits `changes`, a map from path to content, nil to delete the file, on top of `parent`, the version at the tip
    of `branch`, and pushes it, returning the new version; throws when the remote branch moved on. `author`, a
    `{:name :email}` map, is the author of the commit, which Metabase authors when it is nil.")
  (create-branch! [repo branch version]
    "Creates `branch` at `version` and pushes it.")
  (check-connection [repo] [repo settings]
    "Throws unless the repository's remote, or the remote of `settings`, settings not saved yet, can be reached and,
    in a repository that keeps branches, has their `:git-sync-branch` when it isn't blank.")
  (writable? [repo]
    "Whether [[commit!]] and [[create-branch!]] can write to the repository.")
  (keeps-history? [repo]
    "Whether the repository keeps the trees of earlier versions."))
