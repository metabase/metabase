```ts
type SdkActionDefinition = {
  entityId: SdkEntityId;
  kind: "row/create" | "row/update" | "row/delete";
  table?: {
    id: number;
  };
};
```

How a data app names an action: a `defineAction` definition of an implicit
action. The dev preview runs it from its file in the app's repository,
without saving it, and a production build runs the action `entityId` names.

## Properties

<!-- [<snippet properties>] -->

| Property                         | Type                                                           | Description                                                                                                                                                      |
| :------------------------------- | :------------------------------------------------------------- | :--------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| <a id="entityid"></a> `entityId` | [`SdkEntityId`](/docs/latest/embedding/sdk/api/SdkEntityId.md) | -                                                                                                                                                                |
| <a id="kind"></a> `kind`         | `"row/create"` \| `"row/update"` \| `"row/delete"`             | -                                                                                                                                                                |
| <a id="table"></a> ~~`table?`~~  | \{ `id`: `number`; \}                                          | The table the dev preview of an app built against an older SDK runs the action on. **Deprecated** A data app passes a `defineAction` definition without `table`. |
| `table.id`                       | `number`                                                       | -                                                                                                                                                                |

<!-- [<endsnippet properties>] -->
