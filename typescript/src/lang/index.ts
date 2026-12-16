// Languages (specs/languages.md): `ks-utility/lang`. Export each language utility from this file.
export {
  COUNT,
  KEY_PATTERN,
  PLURAL_CATEGORIES,
  isPlural,
  placeholders,
  type Catalog,
  type Entry,
  type Params,
  type PluralCategory,
  type PluralForms,
} from "./catalog.ts";
export { FALLBACK_LANGUAGE, createTranslator, type Translate, type Translations } from "./translate.ts";
export {
  LANGUAGES,
  LANGUAGE_CODE,
  REQUIRED_LANGUAGES,
  isLanguage,
  isLanguageCode,
  languageFallbacks,
  nativeLanguageName,
  parseLanguageChoice,
  resolveLanguage,
  type Language,
  type LanguageChoice,
} from "./language.ts";
export {
  checkCatalogs,
  checkLanguages,
  containsPhrase,
  duplicateKeys,
  fromChromeMessages,
  hindiGlossary,
  type CheckOptions,
  type GlossaryTerm,
  type Term,
} from "./check.ts";
export {
  argumentOrder,
  escapeAndroid,
  escapeCompose,
  resourceFolder,
  resourceName,
  resourceNameProblems,
  toAndroidXml,
  toComposeXml,
} from "./android.ts";
export { qaCheck, type KeyContext, type QaResult } from "./qa.ts";
export { buildMemory, editDistance, lookUp, similarity, type MemoryMatch, type MemoryUnit } from "./memory.ts";
export { PSEUDO_LANGUAGE, pseudoCatalog, pseudoLocalize } from "./pseudo.ts";
export { fromXliff, toXliff, type XliffOptions } from "./xliff.ts";
export type { ResourceTarget } from "./android.ts";
