// Mirrors app/src/main/java/org/castberg/markdowncapture/data/{AppSettings,ProviderConfig}.kt.
// Keep the defaults in step with the app.

export interface ProviderCredential {
	providerName: string;
	apiKey: string;
	customUrl: string;
}

export interface TabConfig {
	id: string;
	name: string;
	providerName: string;
	model: string;
	/** Blank = the default prompt for this tab id (see defaultPromptForTab). */
	systemPrompt: string;
	maxTokens: number;
}

export interface PluginSettings {
	credentials: ProviderCredential[];
	tabs: TabConfig[];
	defaultTab: number;
	/** Default state of the "Replace original note" toggle. */
	replaceByDefault: boolean;
	/** Re-run Nominatim on the stored coordinates instead of copying place/address. */
	regeocode: boolean;
}

export const PROVIDERS: { name: string; baseUrl: string }[] = [
	{ name: "OpenAI", baseUrl: "https://api.openai.com/v1" },
	{ name: "OpenRouter", baseUrl: "https://openrouter.ai/api/v1" },
	{ name: "Google", baseUrl: "https://generativelanguage.googleapis.com/v1beta/openai" },
	{ name: "Mistral", baseUrl: "https://api.mistral.ai/v1" },
	{ name: "Custom", baseUrl: "" },
];

export const DEFAULT_TABS: TabConfig[] = [
	{ id: "capture", name: "Capture", providerName: "OpenAI", model: "gpt-4o-mini", systemPrompt: "", maxTokens: 2000 },
	{ id: "detail", name: "Detail", providerName: "OpenAI", model: "gpt-4o", systemPrompt: "", maxTokens: 4000 },
	{ id: "transcribe", name: "Transcribe", providerName: "Mistral", model: "mistral-ocr-latest", systemPrompt: "", maxTokens: 4000 },
];

export const DEFAULT_SETTINGS: PluginSettings = {
	credentials: PROVIDERS.map((p) => ({ providerName: p.name, apiKey: "", customUrl: "" })),
	tabs: DEFAULT_TABS.map((t) => ({ ...t })),
	defaultTab: 0,
	replaceByDefault: false,
	regeocode: false,
};

export const isMistralOcr = (model: string) => model === "mistral-ocr-latest";
