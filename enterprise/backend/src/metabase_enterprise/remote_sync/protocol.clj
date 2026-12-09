(ns metabase-enterprise.remote-sync.protocol
  "The git repository remote sync reads trees of files from, each named by its version, and writes new ones to.")

(defprotocol Repository
  "A git repository with a remote it fetches from and pushes to."
  (has-version? [repo version]
    "Whether the tree of `version` is known, which it no longer is once a force push dropped it.")
  (file-ids [repo version]
    "The id of the content of each file of the tree of `version` under the top-level folders of an export, by path in
    tree order, the same id for the same content.")
  (read-blobs [repo ids]
    "The content of the file that each of `ids`, ids that [[file-ids]] gives, names, by id.")
  (fetch! [repo]
    "Fetches the branches of the remote, dropping those it no longer has.")
  (branches [repo]
    "The sorted names of the branches of the remote.")
  (default-branch [repo]
    "The name of the default branch of the remote.")
  (version [repo branch]
    "The version at the tip of `branch` as last fetched, or nil when there is no such branch.")
  (commit! [repo branch parent changes message]
    "Commits `changes`, a map from path to content, nil to delete the file, on top of `parent`, the version at the tip
    of `branch`, and pushes it, returning the new version; throws when the remote branch moved on.")
  (create-branch! [repo branch version]
    "Creates `branch` at `version` and pushes it."))
