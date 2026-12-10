import { readFileSync } from 'node:fs';
import { zodOutputFormat } from '@anthropic-ai/sdk/helpers/zod';
import { describe, expect, it } from 'vitest';
import {
  EXTRACT_OUTPUT_FORMAT, EXTRACT_PROMPT_VERSION, EXTRACT_SYSTEM_PROMPT, MATCH_OUTPUT_FORMAT, MATCH_PROMPT_VERSION,
  MATCH_SYSTEM_PROMPT, matchMessage, ModelExtraction, ModelMatch, PROMPTS_DIR,
} from '../src/prompts.ts';

// The prompts and schemas are shared with intake-kotlin (SPEC 6.9): these tests keep the files and the code in step.
describe('prompt files', () => {
  it('sends the committed schemas, which are what the zod schemas give', () => {
    expect(EXTRACT_OUTPUT_FORMAT.schema).toEqual(zodOutputFormat(ModelExtraction).schema);
    expect(MATCH_OUTPUT_FORMAT.schema).toEqual(zodOutputFormat(ModelMatch).schema);
  });

  it('reads each prompt without the final newline', () => {
    for (const [version, text] of [[EXTRACT_PROMPT_VERSION, EXTRACT_SYSTEM_PROMPT], [MATCH_PROMPT_VERSION, MATCH_SYSTEM_PROMPT]] as const) {
      expect(readFileSync(new URL(`${version}.txt`, PROMPTS_DIR), 'utf8').trimEnd()).toBe(text);
      expect(text).toMatch(/^You /);
      expect(text).not.toMatch(/\s$/);
    }
  });

  it('writes the match message with the keys in the documented order', () => {
    const message = matchMessage(
      { rawText: '2 cs gloves', description: 'gloves', unit: 'cs', packSize: null },
      [{ sku: 'SKU-1', description: 'Nitrile gloves', unit: 'box', packSize: 10 }],
    );
    expect(message).toBe(
      '{"line":{"rawText":"2 cs gloves","description":"gloves","unit":"cs","packSize":null},' +
        '"candidates":[{"sku":"SKU-1","description":"Nitrile gloves","unit":"box","unitsPerCase":10}]}',
    );
  });
});
