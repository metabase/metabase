// The layers a request passes between a person and your data, from the Metabase 64 security work.
import {
  blocked,
  connect,
  left,
  render,
  right,
  tile,
  top,
} from "../../../bin/docs-diagram/lib";

const MAIN_Y = 300;
const SIDE_Y = 100;

const person = tile(76, MAIN_Y, "person", "PERSON");
const ipAllowlist = tile(212, MAIN_Y, "filter", "IP ALLOWLIST", {
  sublabels: ["METABASE CLOUD", "APPROVED IPS"],
});
const signIn = tile(348, MAIN_Y, "lock", "SIGN-IN", {
  sublabels: ["SSO OR PASSWORD", "2FA REQUIRED"],
});
const session = tile(484, MAIN_Y, "key", "SESSION", {
  sublabels: ["SIGNED KEY", "REVOCABLE"],
});
const permissions = tile(620, MAIN_Y, "shield", "PERMISSIONS", {
  sublabels: ["VIEW ACCESS", "EVERY SOURCE"],
});
const networks = tile(756, MAIN_Y, "globe", "NETWORK RULES", {
  sublabels: ["PUBLIC ONLY", "ON CLOUD"],
});
const database = tile(886, MAIN_Y, "database", "DATABASE", {
  sublabels: ["READ-ONLY USER"],
});
const otherIps = tile(100, SIDE_Y, "person", "OTHER ADDRESSES", {
  style: "quiet",
});
const privateNetwork = tile(856, SIDE_Y, "database", "PRIVATE NETWORK", {
  style: "quiet",
});

const mainRow = [
  person,
  ipAllowlist,
  signIn,
  session,
  permissions,
  networks,
  database,
];

render({
  out: "docs/installation-and-operation/images/security-layers.png",
  title: "LAYERS BETWEEN A PERSON AND YOUR DATA",
  parts: [
    ...mainRow,
    otherIps,
    privateNetwork,
    ...mainRow.slice(1).map((to, i) => connect([right(mainRow[i]), left(to)])),
    connect([right(otherIps), [ipAllowlist.x, SIDE_Y], top(ipAllowlist)], {
      style: "dashed",
    }),
    connect([top(networks), [networks.x, SIDE_Y], left(privateNetwork)], {
      style: "dashed",
    }),
    blocked(ipAllowlist.x, (SIDE_Y + top(ipAllowlist)[1]) / 2),
    blocked(networks.x, (SIDE_Y + top(networks)[1]) / 2),
  ],
});
