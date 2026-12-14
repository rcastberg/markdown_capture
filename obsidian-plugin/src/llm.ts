// Port of app/src/main/java/org/castberg/markdowncapture/data/LlmClient.kt.
// The prompts and the FILENAME/context wording must stay identical to the app's.

import { arrayBufferToBase64, base64ToArrayBuffer, requestUrl } from "obsidian";

export const DEFAULT_ANALYSIS_PROMPT =
	"You are creating a note for an Obsidian personal knowledge base. " +
	"Analyze the image and write a well-structured markdown note following Obsidian conventions:\n" +
	"- Start with a single # heading that names the main subject\n" +
	"- Use ## subheadings to organize sections\n" +
	"- Use [[wikilinks]] for any concepts, people, places, or topics that would make sense as linked notes\n" +
	"- Add a #tags section at the bottom with relevant tags (e.g. #photo #receipt #whiteboard)\n" +
	"- Describe what you see in detail — objects, people, setting, colors, composition\n" +
	"- If there is any written text visible in the image, include a ## Text section that transcribes or summarizes it\n" +
	"Return only the markdown content — no JSON, no preamble, no code fences.";

export const DEFAULT_MEDIUM_ANALYSIS_PROMPT =
	"You are creating a quick note for an Obsidian personal knowledge base. " +
	"Briefly analyze this image and write a concise markdown note:\n" +
	"- Start with a # heading naming the subject\n" +
	"- Write 2-4 sentences describing the key content\n" +
	"- Add 2-3 relevant #tags at the bottom\n" +
	"Return only the markdown content — no preamble, no code fences.";

export const DEFAULT_TRANSCRIBE_PROMPT =
	"You are transcribing a document for an Obsidian personal knowledge base. " +
	"Transcribe all visible text exactly as it appears. Use markdown formatting:\n" +
	"- Use # headings to match the document's structure\n" +
	"- Preserve lists, tables, and other formatting faithfully\n" +
	"- Use [[wikilinks]] for names, places, and key concepts\n" +
	"- Add a #tags section at the bottom\n" +
	"Return only the markdown content — no JSON, no preamble, no code fences.";

const FILENAME_LINE_INSTRUCTION =
	"\n\nBefore the note itself, output exactly one line in the form " +
	'"FILENAME: <name>" where <name> is a short, lowercase, kebab-case filename ' +
	"(max 50 characters, only letters/numbers/hyphens, no extension) describing the " +
	"main subject of the image. Then leave a blank line, then write the note as instructed above.";

export function defaultPromptForTab(tabId: string): string {
	switch (tabId) {
		case "transcribe":
			return DEFAULT_TRANSCRIBE_PROMPT;
		case "detail":
			return DEFAULT_ANALYSIS_PROMPT;
		default:
			return DEFAULT_MEDIUM_ANALYSIS_PROMPT;
	}
}

function withUserContext(instruction: string, userContext: string): string {
	if (!userContext.trim()) return instruction;
	return (
		`${instruction}\n\n` +
		"Context from the person who took the photo (treat it as accurate and use it to " +
		"interpret the image and shape the note):\n" +
		`<context>\n${userContext.trim()}\n</context>\n\n` +
		"The note must stand on its own: whoever reads it later will NOT see this context. " +
		"Write every fact you take from it (names, places, dates, regions, purpose, etc.) " +
		'explicitly into the note. Never refer to it indirectly, e.g. "as noted", ' +
		'"as mentioned", "the stated region" or "per the context".'
	);
}

function headers(url: string, apiKey: string): Record<string, string> {
	const h: Record<string, string> = {
		Authorization: `Bearer ${apiKey}`,
		"Content-Type": "application/json",
	};
	if (url.includes("openrouter.ai")) {
		h["HTTP-Referer"] = "https://github.com/castberg/obsidian-capture";
		h["X-Title"] = "Markdown Capture";
	}
	return h;
}

async function post(url: string, apiKey: string, body: unknown): Promise<any> {
	const res = await requestUrl({
		url,
		method: "POST",
		headers: headers(url, apiKey),
		body: JSON.stringify(body),
		throw: false,
	});
	if (res.status < 200 || res.status >= 300) {
		throw new Error(`API error ${res.status}: ${res.text}`);
	}
	return res.json;
}

/** analyzeImage / analyzeImages in one: one image or several in a single request. */
export async function analyzeImages(
	baseUrl: string,
	apiKey: string,
	images: ArrayBuffer[],
	model: string,
	systemPrompt: string,
	maxTokens: number,
	userContext: string
): Promise<string> {
	const instruction = images.length === 1 ? "Analyze this image." : `Analyze these ${images.length} images.`;
	const content: unknown[] = images.map((img) => ({
		type: "image_url",
		image_url: { url: `data:image/jpeg;base64,${arrayBufferToBase64(img)}` },
	}));
	content.push({ type: "text", text: withUserContext(instruction, userContext) });

	const trimmed = baseUrl.replace(/\/+$/, "");
	const url = trimmed.endsWith("/chat/completions") ? trimmed : `${trimmed}/chat/completions`;
	const json = await post(url, apiKey, {
		model: model.trim() || "gpt-4o",
		messages: [
			{ role: "system", content: systemPrompt + FILENAME_LINE_INSTRUCTION },
			{ role: "user", content },
		],
		max_tokens: maxTokens,
	});
	const text = json?.choices?.[0]?.message?.content;
	if (typeof text !== "string") throw new Error("Unexpected API response");
	return text.trim();
}

export interface OcrResult {
	markdown: string;
	extractedImages: { id: string; bytes: ArrayBuffer }[];
}

export async function ocrImage(baseUrl: string, apiKey: string, image: ArrayBuffer): Promise<OcrResult> {
	const url = `${baseUrl.replace(/\/+$/, "")}/ocr`;
	const json = await post(url, apiKey, {
		model: "mistral-ocr-latest",
		document: { type: "image_url", image_url: `data:image/jpeg;base64,${arrayBufferToBase64(image)}` },
		include_image_base64: true,
	});
	const parts: string[] = [];
	const extractedImages: OcrResult["extractedImages"] = [];
	(json.pages ?? []).forEach((page: any, i: number) => {
		parts.push(page.markdown ?? "");
		(page.images ?? []).forEach((img: any, j: number) => {
			const raw: string = img.image_base64 ?? "";
			const b64 = raw.includes(",") ? raw.substring(raw.indexOf(",") + 1) : raw;
			if (!b64) return;
			try {
				extractedImages.push({ id: img.id ?? `img-${i}-${j}`, bytes: base64ToArrayBuffer(b64) });
			} catch {
				/* skip undecodable image */
			}
		});
	});
	return { markdown: parts.join("\n\n"), extractedImages };
}

export function sanitizeFilename(name: string): string {
	const s = name
		.trim()
		.toLowerCase()
		.replace(/[^a-z0-9-]/g, "-")
		.replace(/-+/g, "-")
		.replace(/^-+|-+$/g, "")
		.substring(0, 50);
	return s || "captured-image";
}

/** Splits a leading "FILENAME: <name>" line off the model's response. */
export function extractFilename(raw: string): { filename: string | null; markdown: string } {
	const lines = raw.split("\n");
	const firstIdx = lines.findIndex((l) => l.trim() !== "");
	if (firstIdx === -1) return { filename: null, markdown: raw };
	const m = /^FILENAME:\s*(.*)$/i.exec(lines[firstIdx].trim());
	if (!m || !m[1].trim()) return { filename: null, markdown: raw };
	const rest = lines.slice(firstIdx + 1);
	while (rest.length && rest[0].trim() === "") rest.shift();
	return { filename: sanitizeFilename(m[1]), markdown: rest.join("\n") };
}

/** Used when the model didn't include a FILENAME line (e.g. Mistral OCR). */
export function fallbackFilename(markdown: string): string {
	const first = markdown.split("\n").find((l) => l.trim() !== "") ?? "";
	const heading = first.replace(/^[#\s]+/, "");
	return heading ? sanitizeFilename(heading) : `captured-${Date.now()}`;
}

export interface Place {
	name?: string;
	address?: string;
}

export async function reverseGeocode(lat: number, lon: number): Promise<Place> {
	const res = await requestUrl({
		url: `https://nominatim.openstreetmap.org/reverse?format=json&lat=${lat}&lon=${lon}&zoom=18&addressdetails=1`,
		headers: { "User-Agent": "MarkdownCapture/1.0" },
	});
	const json = res.json;
	const a = json.address ?? {};
	const address = [a.road, a.city || a.town || a.village, a.country].filter((s: string) => s).join(", ");
	return { name: json.name || undefined, address: address || undefined };
}
