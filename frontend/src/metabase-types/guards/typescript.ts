import ts from "typescript";

export function isTemplateLiteralType(
  type: ts.Type,
): type is ts.TemplateLiteralType {
  return (type.flags & ts.TypeFlags.TemplateLiteral) !== 0;
}

export function isStringMappingType(
  type: ts.Type,
): type is ts.StringMappingType {
  return (type.flags & ts.TypeFlags.StringMapping) !== 0;
}
