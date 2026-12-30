import { DataApp } from "@metabase/embedding-sdk-react";
import { useState } from "react";

export function AppWithPathSync() {
  const [path, setPath] = useState("store-explorer/orders");

  return (
    <>
      <button onClick={() => setPath("store-explorer/orders")}>Orders</button>
      <DataApp path={path} onPathChange={setPath} />
    </>
  );
}
