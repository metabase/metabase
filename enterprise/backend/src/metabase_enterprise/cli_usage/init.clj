(ns metabase-enterprise.cli-usage.init
  "Startup wiring for the enterprise CLI usage module: loads the scheduled usage trimmer so its `task/init!` runs on
  boot, on every EE instance, matching where CLI usage is collected."
  (:require
   [metabase-enterprise.cli-usage.task.agent-api-usage-trimmer]))
