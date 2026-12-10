# Prompts (SPEC 6.8, 6.9)

The prompts and output schemas both intake implementations send. Each prompt version has one text
(`<version>.txt`, used as the system prompt without the file's final newline) and one schema
(`<version>.schema.json`, sent as the structured-output schema exactly as committed). A document
stores the versions it was read with, so equal versions mean equal prompts.

Changing either file means a new version: copy both files to the next version, change the copies,
and point the code at it. Never edit a version that has been used.

The user messages are part of the contract too:

- **extract**: the document text between tags, `<document>\n{text}\n</document>`.
- **match**: one line of JSON, with keys in this order:
  `{"line":{"rawText","description","unit","packSize"},"candidates":[{"sku","description","unit","unitsPerCase"}]}`.
  `packSize` is the string the model extracted, or null; `unitsPerCase` is the catalog's pack size, or null.

`test/prompts.test.ts` checks that the zod schemas in `src/prompts.ts` give these schemas.
