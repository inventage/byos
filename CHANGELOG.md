# Changelog

All notable changes to this project will be documented in this file. The changes should be categorized under one of these sections: Added, Changed, Deprecated, Removed, Fixed or Security.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).


## [Unreleased]

### Added

- `GraphQLService.executeGraphQLRequest(body)` takes the HTTP request body and returns the response, or null when the body has no `query`.
  A body that isn't JSON or a query with a syntax error comes back as an `errors` response.

### Fixed

- `GraphQLService.executeGraphQLQuery` threw on bad requests, which usually ended as a server error. An `operationName` that matches
  no operation, and several operations without an `operationName` now return an `errors` response without `data`. Fields or
  arguments missing from the database return their message with `"data": null`. No SQL runs in either case. Validation errors no
  longer include `"data": null` ([#14](https://github.com/inventage/byos/issues/14)).
- Connection queries that don't select `edges`, e.g. `{ allFilms { totalCount } }`, `{ allFilms { pageInfo { hasNextPage } } }`
  or `{ allFilms { __typename } }`, failed with a server error. They now return the requested fields. Fragments on a connection,
  its `edges` and its `pageInfo` are now resolved, and `__typename` works on all three ([#5](https://github.com/inventage/byos/issues/5)).

## [1.1.0]-202612081255-28-785fd79

### Added

- `offset` argument, to skip rows before the first returned row and jump to any page.

## [1.0.2]-202606040709-16-c8ea62f

### Changed

- Removed debug output showing result map like `|[{"id" : 32, "createdAt" : "2026-04-28T07:40:27...|`.
- Support variables as part of a GraphQL operation.
- Support nested lookups, in the style of hasura.
- Support for related tables in TableAndConditionService.
- Transform DSL tree to string such that regelwerk can call $replace better and improve performance.

## [1.0.1]-202511241700-5-9af7191

### Added

- Support variables of type array

## [1.0.0]-202510030859-26-e043661

[Artifacts](https://nexus3.inventage.com/#browse/browse:inventage-projectware-maven:com%2Finventage%2Fgraphql%2Fbyos%2F1.0.0-202510030859-26-e043661)

- Initial release

[Unreleased]: https://github.com/inventage/byos/compare/1.1.0...main
[1.0.0]: https://github.com/inventage/byos/compare/00da796...1.0.0
[1.0.1]: https://github.com/inventage/byos/releases/tag/1.0.1
[1.0.2]: https://github.com/inventage/byos/releases/tag/1.0.2
[1.1.0]: https://github.com/inventage/byos/releases/tag/1.1.0
