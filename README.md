# Bring Your Own Schema (BYOS)

[![Build Pipeline](https://img.shields.io/github/actions/workflow/status/inventage/byos/build-pipeline.yml?branch=main&label=build)](https://github.com/inventage/byos/actions/workflows/build-pipeline.yml)

BYOS transpiles GraphQL queries to SQL. It implements the concepts from [my thesis](https://db.cs.uni-tuebingen.de/theses/2023/lukas-sailer/lukas-sailer-2023.pdf) and shows how to bring your own GraphQL schema and turn queries against it into efficient SQL.

## Features

- One SQL query for every root-level query.
- BYOS doesn't generate the GraphQL or SQL schema, and neither contains BYOS-specific code.
- jOOQ checks that the SQL configuration is correct.
- Filtering, sorting and pagination through query arguments.

## Query arguments

The examples use the schema in `src/integration-test/resources/graphql/schema.graphqls`.

### `where`

Restricts the result to rows that match a condition.

```graphql
query {
  filmByIds(where: { film_id: { _in: [1, 2] } }) {
    edges { node { film_id title } }
  }
}
```

With variables `{ "titles": ["ACADEMY DINOSAUR", "ACE GOLDFINGER"] }`:

```graphql
query FilmsByTitle($titles: [String]) {
  filmByIds(where: { title: { _in: $titles } }) {
    edges { node { film_id title } }
  }
}
```

### `orderBy`

Sets the order of the result.

```graphql
query {
  allFilms(orderBy: [{ title: asc }]) {
    edges { node { film_id title } }
  }
}
```

### `limit`

Caps the number of results.

```graphql
query {
  filmByIds(limit: 3) {
    edges { node { film_id title } }
  }
}
```

### `offset`

Skips that many rows before the first returned row, so a client can jump to any page. Combine it with `limit` and an `orderBy` that gives a stable order.

```graphql
query {
  allFilms(orderBy: [{ film_id: asc }], limit: 20, offset: 40) {
    edges { node { film_id title } }
    totalCount
  }
}
```

- `totalCount` ignores `offset` and `limit`.
- `pageInfo.hasNextPage` takes the skipped rows into account.

> [!NOTE]
> PostgreSQL still reads the skipped rows, so a large offset is slow. To page deep into big tables, use the `after` cursor instead.

## Project structure

| Path | Contents |
| --- | --- |
| `src/main` | The BYOS implementation |
| `src/integration-test/kotlin/example` | Example Spring Boot application and its tests |
| `src/integration-test/resources/graphql` | GraphQL schema of the example |
| `src/integration-test/java-generated` | jOOQ classes for the sakila database (committed) |

## Running the example

1. Start the sakila database in Docker on port 5432:

   ```sh
   ./setup_db.sh
   ```

2. Run the `main` method in `ByosApplication.kt`.
3. Send queries to `http://localhost:8080`, or open GraphiQL at `http://localhost:8080/graphiql`.

The dump in `src/integration-test/resources/full_dump.sql` is the [sakila](https://github.com/jOOQ/sakila/tree/main/postgres-sakila-db) database with one extra column:

```sql
ALTER TABLE category
    ADD COLUMN parent_category_id INTEGER;
```

### Using your own database

- Point the jOOQ connection at your database. BYOS supports PostgreSQL only and refuses to start with any other SQL dialect.
- Write a GraphQL schema that matches the SQL schema.
- Define the relationships and how to resolve them.

## Tests

```sh
./gradlew integrationTest
```

Runs the integration tests against a throwaway Postgres 17 container loaded with the sakila dump. Testcontainers starts it on a random port and removes it afterwards, so port 5432 can stay in use. Docker must be running.

```sh
./gradlew generateJooq
```

Regenerates the jOOQ classes against the same kind of container. It only runs when `src/integration-test/java-generated` is missing or empty.

## Further reading

The [thesis](https://db.cs.uni-tuebingen.de/theses/2023/lukas-sailer/lukas-sailer-2023.pdf) explains the approach and the implementation in detail.
