const legacyIconSource =
  /^metabase\/ui(?:\/components(?:\/icons\/Icon(?:\/Icon)?)?)?$/;

module.exports = {
  meta: {
    type: "suggestion",
    schema: [],
    messages: {
      fixedName:
        "Import the SVG component directly instead of using a fixed name with the legacy Icon.",
    },
  },
  create(context) {
    return {
      "JSXOpeningElement[name.type='JSXIdentifier'] > JSXAttribute[name.name='name']"(
        node,
      ) {
        const value =
          node.value?.type === "JSXExpressionContainer"
            ? node.value.expression
            : node.value;
        if (
          !(value?.type === "Literal" && typeof value.value === "string") &&
          !(value?.type === "TemplateLiteral" && value.expressions.length === 0)
        ) {
          return;
        }

        const name = node.parent.name.name;
        let scope = context.sourceCode.getScope(node);
        while (scope && !scope.set.has(name)) {
          scope = scope.upper;
        }
        const [definition] = scope?.set.get(name)?.defs ?? [];
        if (
          definition?.type === "ImportBinding" &&
          definition.node.type === "ImportSpecifier" &&
          definition.node.imported.name === "Icon" &&
          legacyIconSource.test(definition.parent.source.value)
        ) {
          context.report({ node, messageId: "fixedName" });
        }
      },
    };
  },
};
