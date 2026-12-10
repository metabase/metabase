// The compat spec reads this log to check the order of the files and the
// process that ran each one. Not a fixture itself.
const fs = require("node:fs");
const path = require("node:path");

function recordRun(file) {
  const log = process.env.HARNESS_COMPAT_RUN_LOG;
  if (log) {
    fs.appendFileSync(log, `${path.basename(file)} ${process.pid}\n`);
  }
}

module.exports = { recordRun };
