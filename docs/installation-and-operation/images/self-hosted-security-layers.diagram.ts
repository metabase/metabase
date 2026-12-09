// The layers around a self-hosted Metabase, for docs/installation-and-operation/security-best-practices-self-hosting.md.
import {
  CORNER_RADIUS,
  blocked,
  chip,
  connect,
  left,
  render,
  right,
  tile,
  top,
} from "../../../bin/docs-diagram/lib";

const MAIN_Y = 300;
const SIDE_Y = 100;
const BRANCH_X = 630;

const people = tile(96, MAIN_Y, "person", "PEOPLE");
const proxy = tile(330, MAIN_Y, "shield", "PROXY OR LOAD BALANCER", {
  sublabels: ["TERMINATES TLS", "FIREWALL OR WAF"],
});
const metabase = tile(560, MAIN_Y, "metabase", "YOUR METABASE", {
  sublabels: ["SSO WITH MFA", "FEW ADMINS", "ALL USERS RESTRICTED"],
});
const warehouse = tile(860, MAIN_Y, "database", "DATA WAREHOUSE", {
  sublabels: ["READ-ONLY USER", "TLS"],
});
const appDb = tile(860, SIDE_Y, "database", "APPLICATION DATABASE", {
  sublabels: ["ENCRYPTED SECRETS", "SIGNED SESSIONS", "BACKED UP"],
  style: "quiet",
});

render({
  out: "docs/installation-and-operation/images/self-hosted-security-layers.png",
  title: "LAYERS AROUND A SELF-HOSTED METABASE",
  parts: [
    people,
    proxy,
    metabase,
    warehouse,
    appDb,
    connect([right(people), left(proxy)]),
    connect([right(proxy), left(metabase)]),
    connect([right(metabase), left(warehouse)]),
    connect([[BRANCH_X, MAIN_Y], [BRANCH_X, SIDE_Y], left(appDb)], {
      style: "quiet",
    }),
    connect(
      [top(people), [people.x, SIDE_Y], [metabase.x, SIDE_Y], top(metabase)],
      {
        style: "dashed",
      },
    ),
    chip((right(people)[0] + left(proxy)[0]) / 2, MAIN_Y, "HTTPS"),
    chip((right(proxy)[0] + left(metabase)[0]) / 2, MAIN_Y, "PROXY ONLY"),
    chip((BRANCH_X + left(warehouse)[0]) / 2, MAIN_Y, "QUERIES"),
    chip((BRANCH_X + left(appDb)[0]) / 2, SIDE_Y, "STORES SECRETS"),
    chip((people.x + metabase.x) / 2, SIDE_Y, "DIRECT TO METABASE'S PORT"),
    blocked(metabase.x, (SIDE_Y + CORNER_RADIUS + top(metabase)[1]) / 2),
  ],
});
