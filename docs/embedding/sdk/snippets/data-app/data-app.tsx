import {
  DataApp,
  MetabaseProvider,
  defineMetabaseAuthConfig,
} from "@metabase/embedding-sdk-react";
// [<snippet example>]
import { useState } from "react";

const authConfig = defineMetabaseAuthConfig({
  metabaseInstanceUrl: "https://your-metabase.example.com",
});

export default function App() {
  return (
    <MetabaseProvider authConfig={authConfig}>
      <DataApp path="store-explorer" />
    </MetabaseProvider>
  );
}
// [<endsnippet example>]

export const SizedApp = () => (
  // [<snippet size>]
  <DataApp path="store-explorer" height="100vh" />
  // [<endsnippet size>]
);

export const AppWithInitialPath = () => (
  // [<snippet initial-path>]
  <DataApp initialPath="store-explorer/orders" />
  // [<endsnippet initial-path>]
);

// [<snippet path-sync>]
export function AppWithPathSync() {
  const [path, setPath] = useState("store-explorer/orders");

  return (
    <>
      <button onClick={() => setPath("store-explorer/orders")}>Orders</button>
      <DataApp path={path} onPathChange={setPath} />
    </>
  );
}
// [<endsnippet path-sync>]

// [<snippet api-key>]
const localAuthConfig = defineMetabaseAuthConfig({
  metabaseInstanceUrl: "https://your-metabase.example.com",
  apiKey: "YOUR_API_KEY",
});

export function LocalApp() {
  return (
    <MetabaseProvider authConfig={localAuthConfig}>
      <DataApp path="store-explorer" />
    </MetabaseProvider>
  );
}
// [<endsnippet api-key>]
