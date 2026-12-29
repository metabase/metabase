/* eslint-disable no-console */
import { text } from "stream/consumers";

import { compileItems } from "./compile";
import { parseRequest } from "./request";

// stdout is only for the response, and Lib logs to the console
console.log = console.error;
console.info = console.error;
console.debug = console.error;

// Lib keeps the process alive, and a pipe can take the output in parts. So exit when all of it is written.
function writeAndExit(
  stream: NodeJS.WriteStream,
  output: string,
  exitCode: number,
) {
  stream.write(output, () => process.exit(exitCode));
}

async function main() {
  try {
    const response = compileItems(parseRequest(await text(process.stdin)));
    writeAndExit(process.stdout, JSON.stringify(response), 0);
  } catch (error) {
    const message = error instanceof Error ? error.message : String(error);
    writeAndExit(process.stderr, `${message}\n`, 1);
  }
}

main();
