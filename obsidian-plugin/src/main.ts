import {
	App,
	Modal,
	Notice,
	Plugin,
	PluginSettingTab,
	Setting,
	TAbstractFile,
	TFile,
	TFolder,
	normalizePath,
} from "obsidian";
import {
	analyzeImages,
	defaultPromptForTab,
	extractFilename,
	fallbackFilename,
	ocrImage,
	reverseGeocode,
} from "./llm";
import { DEFAULT_SETTINGS, PROVIDERS, PluginSettings, TabConfig, isMistralOcr } from "./settings";

/** "2026-12-01" from "2026-12-01-whiteboard-notes". */
const DATE_PREFIX = /^\d{4}-\d{2}-\d{2}/;
/** Image names the app writes for a multi-image capture: "image-1.jpg", "image-2.jpg", … */
const MULTI_IMAGE_NAME = /^image-(\d+)\.jpg$/;

/** A saved capture: the note, its folder and the images in its _resources folder. */
interface Capture {
	note: TFile;
	dir: string; // folder holding the note ("" for the vault root)
	resources: TFolder;
	images: TFile[];
}

interface Location {
	latitude: number;
	longitude: number;
	place?: string;
	address?: string;
}

const join = (dir: string, name: string) => normalizePath(dir ? `${dir}/${name}` : name);

const yamlQuote = (v: string) => `"${v.replace(/\\/g, "\\\\").replace(/"/g, '\\"').replace(/\n/g, " ")}"`;

function buildFrontmatter(loc: Location | null, model: string, userContext: string): string {
	let s = "---\n";
	if (loc) {
		s += `latitude: ${loc.latitude}\n`;
		s += `longitude: ${loc.longitude}\n`;
		if (loc.place) s += `place: ${yamlQuote(loc.place)}\n`;
		if (loc.address) s += `address: ${yamlQuote(loc.address)}\n`;
		s += `map: ${yamlQuote(`https://www.google.com/maps?q=${loc.latitude},${loc.longitude}`)}\n`;
	}
	if (model.trim()) s += `model: ${yamlQuote(model)}\n`;
	if (userContext.trim()) s += `context: ${yamlQuote(userContext)}\n`;
	return s + "---\n\n";
}

const escapeRegex = (s: string) => s.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");

export default class MarkdownCapturePlugin extends Plugin {
	settings!: PluginSettings;

	async onload() {
		await this.loadSettings();
		this.addSettingTab(new CaptureSettingTab(this.app, this));

		this.addCommand({
			id: "resubmit-capture",
			name: "Resubmit capture",
			checkCallback: (checking) => {
				const file = this.app.workspace.getActiveFile();
				const capture = file && this.findCapture(file);
				if (!capture) return false;
				if (!checking) new ResubmitModal(this.app, this, capture).open();
				return true;
			},
		});

		this.registerEvent(
			this.app.workspace.on("file-menu", (menu, file: TAbstractFile) => {
				if (!(file instanceof TFile)) return;
				const capture = this.findCapture(file);
				if (!capture) return;
				menu.addItem((item) =>
					item
						.setTitle("Resubmit capture")
						.setIcon("refresh-cw")
						.onClick(() => new ResubmitModal(this.app, this, capture).open())
				);
			})
		);
	}

	async loadSettings() {
		const data = (await this.loadData()) ?? {};
		this.settings = Object.assign({}, DEFAULT_SETTINGS, data);
		// A provider added to PROVIDERS later still gets a credential row.
		for (const p of PROVIDERS) {
			if (!this.settings.credentials.some((c) => c.providerName === p.name)) {
				this.settings.credentials.push({ providerName: p.name, apiKey: "", customUrl: "" });
			}
		}
		if (!this.settings.tabs?.length) this.settings.tabs = DEFAULT_SETTINGS.tabs.map((t) => ({ ...t }));
	}

	async saveSettings() {
		await this.saveData(this.settings);
	}

	/** The capture behind a note, or null if the note has no _resources/<name>/ images. */
	findCapture(note: TFile): Capture | null {
		if (note.extension !== "md") return null;
		const dir = note.parent && note.parent.path !== "/" ? note.parent.path : "";
		const resources = this.app.vault.getAbstractFileByPath(join(dir, `_resources/${note.basename}`));
		if (!(resources instanceof TFolder)) return null;

		const single = resources.children.find((f) => f instanceof TFile && f.name === "image.jpg");
		const images = single
			? [single as TFile]
			: resources.children
					.filter((f): f is TFile => f instanceof TFile && MULTI_IMAGE_NAME.test(f.name))
					.sort((a, b) => +MULTI_IMAGE_NAME.exec(a.name)![1] - +MULTI_IMAGE_NAME.exec(b.name)![1]);
		if (!images.length) return null;
		return { note, dir, resources, images };
	}

	private resolveCredential(tab: TabConfig): { baseUrl: string; apiKey: string } {
		const cred = this.settings.credentials.find((c) => c.providerName === tab.providerName);
		const baseUrl =
			tab.providerName === "Custom"
				? cred?.customUrl ?? ""
				: PROVIDERS.find((p) => p.name === tab.providerName)?.baseUrl ?? "";
		if (!cred?.apiKey && tab.providerName !== "Custom") {
			throw new Error(`No API key set for ${tab.providerName} (plugin settings)`);
		}
		if (!baseUrl) throw new Error(`No base URL for ${tab.providerName}`);
		return { baseUrl, apiKey: cred?.apiKey ?? "" };
	}

	private async location(fm: Record<string, any> | undefined): Promise<Location | null> {
		const lat = Number(fm?.latitude);
		const lon = Number(fm?.longitude);
		if (fm?.latitude == null || fm?.longitude == null || isNaN(lat) || isNaN(lon)) return null;
		const loc: Location = { latitude: lat, longitude: lon, place: fm?.place, address: fm?.address };
		if (this.settings.regeocode || (!loc.place && !loc.address)) {
			try {
				const p = await reverseGeocode(lat, lon);
				loc.place = p.name;
				loc.address = p.address;
			} catch {
				/* best effort, as in the app */
			}
		}
		return loc;
	}

	/**
	 * Re-analyses a capture's images with [tab]. With [replace], the new note takes the old one's
	 * place and date prefix. Order, as in the app, so a failure never loses the original: the LLM
	 * runs first and a failed analysis stops here; the original is then renamed aside, the new
	 * files written, and only then the original moved to the trash. Any failure after the move
	 * removes the partial new files and renames the original back.
	 */
	async resubmit(capture: Capture, tab: TabConfig, replace: boolean): Promise<TFile> {
		const vault = this.app.vault;
		const fm = this.app.metadataCache.getFileCache(capture.note)?.frontmatter;
		const userContext = fm?.context != null ? String(fm.context) : "";
		const images = await Promise.all(capture.images.map((f) => vault.readBinary(f)));

		// ── 1. Analysis ──
		const { baseUrl, apiKey } = this.resolveCredential(tab);
		let markdown: string;
		let filename: string | null = null;
		let ocrImages: { id: string; bytes: ArrayBuffer }[] = [];
		if (isMistralOcr(tab.model)) {
			const parts: string[] = [];
			for (const img of images) {
				const r = await ocrImage(baseUrl, apiKey, img);
				parts.push(r.markdown);
				ocrImages.push(...r.extractedImages);
			}
			markdown = parts.join("\n\n---\n\n");
		} else {
			const prompt = tab.systemPrompt.trim() || defaultPromptForTab(tab.id);
			const raw = await analyzeImages(baseUrl, apiKey, images, tab.model, prompt, tab.maxTokens, userContext);
			({ filename, markdown } = extractFilename(raw));
		}
		filename = filename ?? fallbackFilename(markdown);
		const location = await this.location(fm);

		// ── 2. Move the original aside ──
		const oldBase = capture.note.basename;
		let moved: { note: TFile; res: TFolder } | null = null;
		if (replace) {
			const tmp = `${oldBase}.replacing`;
			await vault.rename(capture.note, join(capture.dir, `${tmp}.md`));
			try {
				await vault.rename(capture.resources, join(capture.dir, `_resources/${tmp}`));
			} catch (e) {
				await vault.rename(capture.note, join(capture.dir, `${oldBase}.md`));
				throw new Error(`Could not move the original images aside: ${e}`);
			}
			moved = { note: capture.note, res: capture.resources };
		}

		// ── 3. Write the new note ──
		const datePrefix = (replace && DATE_PREFIX.exec(oldBase)?.[0]) || window.moment().format("YYYY-MM-DD");
		const written: string[] = [];
		let newNote: TFile;
		try {
			newNote = await this.writeNote(capture.dir, `${datePrefix}-${filename}`, images, markdown, ocrImages, location, tab.model, userContext, written);
		} catch (e) {
			for (const p of written.reverse()) {
				const f = vault.getAbstractFileByPath(p);
				if (f) await vault.delete(f, true).catch(() => {});
			}
			if (moved) {
				await vault.rename(moved.note, join(capture.dir, `${oldBase}.md`)).catch(() => {});
				await vault.rename(moved.res, join(capture.dir, `_resources/${oldBase}`)).catch(() => {});
			}
			throw e;
		}

		// ── 4. Drop the original (to the trash, so it can still be recovered) ──
		if (moved) {
			await vault.trash(moved.note, true);
			await vault.trash(moved.res, true);
		}
		return newNote;
	}

	private async writeNote(
		dir: string,
		candidate: string,
		images: ArrayBuffer[],
		markdown: string,
		ocrImages: { id: string; bytes: ArrayBuffer }[],
		location: Location | null,
		model: string,
		userContext: string,
		written: string[]
	): Promise<TFile> {
		const vault = this.app.vault;
		const adapter = vault.adapter;
		const resRoot = join(dir, "_resources");
		if (!(await adapter.exists(resRoot))) await vault.createFolder(resRoot);

		const taken = async (n: string) =>
			(await adapter.exists(join(dir, `${n}.md`))) || (await adapter.exists(join(resRoot, n)));
		let base = candidate;
		for (let n = 2; await taken(base); n++) base = `${candidate}-${n}`;

		const noteDir = join(resRoot, base);
		await vault.createFolder(noteDir);
		written.push(noteDir);

		let imageRefs = "";
		if (images.length === 1) {
			await vault.createBinary(join(noteDir, "image.jpg"), images[0]);
			imageRefs = `![${base}](_resources/${base}/image.jpg)\n`;
		} else {
			for (let i = 0; i < images.length; i++) {
				await vault.createBinary(join(noteDir, `image-${i + 1}.jpg`), images[i]);
				imageRefs += `![${base}-${i + 1}](_resources/${base}/image-${i + 1}.jpg)\n`;
			}
		}

		let body = markdown;
		for (let i = 0; i < ocrImages.length; i++) {
			const name = `extracted-${i + 1}.jpg`;
			await vault.createBinary(join(noteDir, name), ocrImages[i].bytes);
			body = body.replace(
				new RegExp(`!\\[[^\\]]*]\\(${escapeRegex(ocrImages[i].id)}\\)`, "g"),
				`![[_resources/${base}/${name}]]`
			);
		}

		const content = `${buildFrontmatter(location, model, userContext)}${body}\n\n${imageRefs}`;
		const mdPath = join(dir, `${base}.md`);
		const file = await vault.create(mdPath, content);
		written.push(mdPath);
		return file;
	}
}

class ResubmitModal extends Modal {
	private tabIndex: number;
	private replace: boolean;

	constructor(app: App, private plugin: MarkdownCapturePlugin, private capture: Capture) {
		super(app);
		const s = plugin.settings;
		this.tabIndex = Math.min(Math.max(s.defaultTab, 0), s.tabs.length - 1);
		this.replace = s.replaceByDefault;
	}

	onOpen() {
		const { contentEl } = this;
		const s = this.plugin.settings;
		const n = this.capture.images.length;
		const fm = this.app.metadataCache.getFileCache(this.capture.note)?.frontmatter;
		this.setTitle?.("Resubmit capture");
		contentEl.createEl("p", {
			text: `${this.capture.note.basename} — ${n} image${n > 1 ? "s" : ""}` + (fm?.model ? `, was ${fm.model}` : ""),
		});
		if (fm?.context) contentEl.createEl("p", { text: `Context: ${fm.context}`, cls: "setting-item-description" });

		new Setting(contentEl).setName("Tab").addDropdown((d) => {
			s.tabs.forEach((t, i) => d.addOption(String(i), `${t.name} (${t.model})`));
			d.setValue(String(this.tabIndex)).onChange((v) => (this.tabIndex = +v));
		});
		new Setting(contentEl)
			.setName("Replace original note")
			.setDesc("Keep the date prefix and move the original to the trash once the new note is saved.")
			.addToggle((t) => t.setValue(this.replace).onChange((v) => (this.replace = v)));
		new Setting(contentEl).addButton((b) =>
			b
				.setButtonText("Resubmit")
				.setCta()
				.onClick(() => {
					this.close();
					this.run();
				})
		);
	}

	private async run() {
		const tab = this.plugin.settings.tabs[this.tabIndex];
		const n = this.capture.images.length;
		const notice = new Notice(`Analysing ${n > 1 ? `${n} images` : "image"} with ${tab.name}…`, 0);
		try {
			const file = await this.plugin.resubmit(this.capture, tab, this.replace);
			notice.hide();
			new Notice(`${this.replace ? "Replaced" : "Saved"}: ${file.basename}`);
			await this.app.workspace.getLeaf(false).openFile(file);
		} catch (e) {
			notice.hide();
			const msg = e instanceof Error ? e.message : String(e);
			new Notice(`Resubmit failed${this.replace ? " (original kept)" : ""}: ${msg}`, 10000);
			console.error("markdown-capture-resubmit", e);
		}
	}

	onClose() {
		this.contentEl.empty();
	}
}

class CaptureSettingTab extends PluginSettingTab {
	constructor(app: App, private plugin: MarkdownCapturePlugin) {
		super(app, plugin);
	}

	display() {
		const { containerEl } = this;
		const s = this.plugin.settings;
		const save = () => this.plugin.saveSettings();
		containerEl.empty();

		containerEl.createEl("h3", { text: "API keys" });
		containerEl.createEl("p", {
			cls: "setting-item-description",
			text: "Stored in this plugin's data.json inside the vault: it syncs wherever the vault does.",
		});
		for (const cred of s.credentials) {
			const row = new Setting(containerEl).setName(cred.providerName).addText((t) => {
				t.inputEl.type = "password";
				t.setPlaceholder("API key").setValue(cred.apiKey).onChange(async (v) => {
					cred.apiKey = v.trim();
					await save();
				});
			});
			if (cred.providerName === "Custom") {
				row.addText((t) =>
					t.setPlaceholder("https://host/v1").setValue(cred.customUrl).onChange(async (v) => {
						cred.customUrl = v.trim();
						await save();
					})
				);
			}
		}

		containerEl.createEl("h3", { text: "General" });
		new Setting(containerEl).setName("Default tab").addDropdown((d) => {
			s.tabs.forEach((t, i) => d.addOption(String(i), t.name));
			d.setValue(String(s.defaultTab)).onChange(async (v) => {
				s.defaultTab = +v;
				await save();
			});
		});
		new Setting(containerEl)
			.setName("Replace by default")
			.setDesc("Initial state of the \"Replace original note\" switch.")
			.addToggle((t) => t.setValue(s.replaceByDefault).onChange(async (v) => {
				s.replaceByDefault = v;
				await save();
			}));
		new Setting(containerEl)
			.setName("Look up place again")
			.setDesc("Re-run Nominatim on the stored coordinates instead of copying place/address from the old note.")
			.addToggle((t) => t.setValue(s.regeocode).onChange(async (v) => {
				s.regeocode = v;
				await save();
			}));

		containerEl.createEl("h3", { text: "Tabs" });
		s.tabs.forEach((tab, i) => {
			const isOcr = isMistralOcr(tab.model);
			new Setting(containerEl)
				.setName(`Tab ${i + 1}`)
				.setHeading()
				.addExtraButton((b) =>
					b.setIcon("trash").setTooltip("Delete tab").setDisabled(s.tabs.length <= 1).onClick(async () => {
						s.tabs.splice(i, 1);
						s.defaultTab = Math.min(s.defaultTab, s.tabs.length - 1);
						await save();
						this.display();
					})
				);
			new Setting(containerEl).setName("Name").addText((t) =>
				t.setValue(tab.name).onChange(async (v) => {
					tab.name = v;
					await save();
				})
			);
			new Setting(containerEl).setName("Provider").addDropdown((d) => {
				PROVIDERS.forEach((p) => d.addOption(p.name, p.name));
				d.setValue(tab.providerName).onChange(async (v) => {
					tab.providerName = v;
					await save();
				});
			});
			new Setting(containerEl)
				.setName("Model")
				.setDesc("mistral-ocr-latest uses Mistral's /ocr endpoint and ignores the prompt.")
				.addText((t) =>
					t.setValue(tab.model).onChange(async (v) => {
						const wasOcr = isMistralOcr(tab.model);
						tab.model = v.trim();
						await save();
						if (wasOcr !== isMistralOcr(tab.model)) this.display();
					})
				);
			new Setting(containerEl).setName("Max tokens").addText((t) =>
				t.setValue(String(tab.maxTokens)).onChange(async (v) => {
					const n = parseInt(v, 10);
					if (n > 0) {
						tab.maxTokens = n;
						await save();
					}
				})
			);
			if (!isOcr) {
				new Setting(containerEl)
					.setName("System prompt")
					.setDesc("Blank = the app's default prompt for this tab.")
					.addTextArea((t) => {
						t.inputEl.rows = 6;
						t.inputEl.style.width = "100%";
						t.setPlaceholder(defaultPromptForTab(tab.id)).setValue(tab.systemPrompt).onChange(async (v) => {
							tab.systemPrompt = v;
							await save();
						});
					})
					.addExtraButton((b) =>
						b.setIcon("rotate-ccw").setTooltip("Reset to default").onClick(async () => {
							tab.systemPrompt = "";
							await save();
							this.display();
						})
					);
			}
		});

		new Setting(containerEl).addButton((b) =>
			b.setButtonText("Add tab").onClick(async () => {
				s.tabs.push({
					id: `custom-${Date.now()}`,
					name: "New tab",
					providerName: "OpenAI",
					model: "gpt-4o-mini",
					systemPrompt: "",
					maxTokens: 2000,
				});
				await save();
				this.display();
			})
		);
	}
}
