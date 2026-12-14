# Java imports

Apply this rule to production, unit test and integration test Java sources in all services and libraries.

- Declare imports at the top of the file after the package declaration. Use simple class names in code, including annotations, generic types and class literals.
- When two types share a name, import the enclosing type for a nested class and use `Outer.Inner` where possible.
- Preserve package-qualified strings used by configuration, reflection and external contracts. Do not edit generated sources.
