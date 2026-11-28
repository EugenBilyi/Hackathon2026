During the hackathon you can use language models running on the PERUN supercomputer (TU Košice) for free. Use them in the browser, in VS Code / OpenCode while coding, or in your own app through the API. The API is compatible with OpenAI, so it works with most libraries and tools.

Already have your own AI setup (another provider, a local model, …)? Use whatever you like – this service is an optional extra, not a requirement.

API address (base URL)	https://api.telit-hackathon2026.com/v1
Chat in the browser	https://chat.telit-hackathon2026.com
Service status	https://start.telit-hackathon2026.com/status/
Live from PERUN	https://start.telit-hackathon2026.com/stats – what the supercomputer's GPUs are doing for the hackathon right now
Your API key	at the top of this page after signing in, starts with sk- (personal, do not share it)
Models
Write the model name exactly as in the first column – lowercase, with dots and dashes, e.g. "model": "deepseek-v4.1-flash". Without the perun/ prefix (that is only in OpenCode) and without the (PERUN) suffix (that is only in the VS Code model picker). The Copy button next to the name copies it.

Model name (model)	What it is	Context	Speed	Now
deepseek-v4.1-flashCopy	DeepSeek-V4.1-Flash-1017 – recommended to start, chat, coding, tool calling, agents, thinks before answering. best balance of quality and speed – good for most work and agents	262,144	~231 tok/s	running
glm-5.3-flashCopy	GLM-5.3-Flash – chat, coding, tool calling, agents, thinks before answering, understands images. fast and strong for coding and agents	262,144	~96 tok/s	running
gpt-oss-120bCopy	gpt-oss-120b – chat, coding, tool calling, agents, counts 0.5× against the budget. the fastest; good Slovak, short answers, autocomplete	131,072	~358 tok/s, ~137 when busy	running
bge-m3Copy	bge-m3 – embeddings (search, RAG) – /v1/embeddings, counts 0.1× against the budget	8,192	–	running
qwen3-embedding-4bCopy	Qwen3-Embedding-4B – embeddings (search, RAG) – /v1/embeddings, counts 0.25× against the budget	8,192	–	running
Speed = tokens per second of one answer, measured on PERUN (alone / when busy: 32 people at once on one copy of the model). One token is about ¾ of an English word (less in Slovak); 20 tok/s is about as fast as you read. Models that think spend part of the tokens on thinking before the answer appears.

The table is live – it shows the models running right now; the organizers may start or stop models during the event. The same list for your code: GET https://api.telit-hackathon2026.com/v1/models (with your key) or https://start.telit-hackathon2026.com/api/models (no key, with context and capabilities). Rarely used models may fall asleep and wake up on the first request – the Now column shows when a waking model will be ready. While it wakes up, the chat and coding tools get a short message with the expected time instead of an error, the PERUN extension for VS Code waits and sends your question automatically, and the API answers 503 with the expected time in the message and a Retry-After header (seconds; the official OpenAI libraries wait and retry on their own).

The chat models "think" before answering (reasoning). Want faster, shorter answers? Depending on the model, either reasoning_effort="low" or extra_body={"chat_template_kwargs": {"enable_thinking": False}} turns the thinking down – try both. Strong models with a coefficient above 1 use your budget faster; use them for the hard parts.

The Speed column shows how many tokens per second one answer gets: when the model is idle and when busy (32 people at once on one copy of the model), measured by a load test on PERUN. How to choose: for quick iterations, autocomplete and agents with many steps, pick a fast model; for hard design, debugging and long context, the strongest one, even if it is slower. When many people use a model at once, its several copies on PERUN share the load, so the speed drops only a little. If a model is still slow (everybody wants the strongest one), switch to another model from the table – a faster one does most of the work, keep the strong one for the hard questions. We move capacity between models during the event according to demand; if an answer is ever cut off, simply send the request again.

1. Check your key (30 seconds)
At the top of this page you see your key, its status, your limits and the usage of you and your team. The code examples below already contain your key, just copy them.

Test in a terminal (macOS, Linux, Git Bash on Windows):

export PERUN_API_KEY="sk-acNSLy66b24HDReW6-3jmg"
curl https://api.telit-hackathon2026.com/v1/chat/completions \
  -H "Authorization: Bearer $PERUN_API_KEY" \
  -H "Content-Type: application/json" \
  -d '{"model": "deepseek-v4.1-flash", "messages": [{"role": "user", "content": "Say hello in Slovak."}]}'Copy
The answer contains "content": "Ahoj! ...". If you see an error, check Troubleshooting.

2. Chat in the browser
Click Chat ↗ in the menu of this portal – the chat opens already signed in. Or open https://chat.telit-hackathon2026.com and sign in with the same e-mail and password as for this portal. Both stay signed in on your computer (the portal for 7 days, the chat for 4 weeks).
Pick a model at the top and start typing. Use + to upload documents (PDF, DOCX, TXT) and ask about them.
Change your password only here in the portal (Change password at the top); it applies to the portal and the chat.
The chat does not need an API key; its usage counts against your personal or team budget (see Limits).

3. VS Code – GitHub Copilot Chat
The PERUN extension adds our models to the Copilot Chat model picker and keeps the list up to date by itself – models that the organizers start appear, stopped ones disappear, sleeping ones are marked (they wake up on the first question). Requires VS Code 1.104 or newer and a GitHub account signed in to Copilot (Copilot Free is enough).

Download the extension perungate-vscode-chat.vsix.
In VS Code open Extensions (Ctrl/Cmd+Shift+X) → … at the top → Install from VSIX… → pick the file. (Terminal alternative: code --install-extension perungate-vscode-chat.vsix.)
Click Connect VS Code in the VS Code + Copilot Chat box at the top of this page and allow the browser to open VS Code – the extension saves the key (in VS Code's secret storage). Alternative: Ctrl/Cmd+Shift+P → PERUN: Set API key and paste the key.
In the Chat panel open the model picker → Manage Models… → PERUN (Hackathon TelIT) and tick the models you want. Then pick a model ending with (PERUN) and the Agent mode.

New version of the extension: steps 1 and 2 again (the version is shown at the top of this page), your key stays.

The tooltip of each model says whether it runs, starts or sleeps and how fast it uses your budget. PERUN: Refresh model list reloads the list at once (otherwise every 2 minutes).
If you have Copilot Business/Enterprise from an employer and the PERUN models do not appear, your organization disabled models from extensions. Use a personal GitHub account or OpenCode.
Chat and agent go through PERUN. Inline code completions (grey text) always go through GitHub Copilot.
Without the extension (Custom Endpoint): model picker → Manage Models… → Add Models → Custom Endpoint → name Perun, your API key, API type Chat Completions; in the opened chatLanguageModels.json replace the "models": [...] array with vscode-models.json. The file always contains the models running right now, but VS Code does not update it – download it again when the models change.

4. OpenCode (terminal coding agent)
Install OpenCode from opencode.ai.
Set your key (add it to ~/.zshrc or ~/.bashrc, on Windows setx PERUN_API_KEY "sk-..."):
export PERUN_API_KEY="sk-acNSLy66b24HDReW6-3jmg"Copy
Download opencode.json to ~/.config/opencode/opencode.json:
mkdir -p ~/.config/opencode
curl -o ~/.config/opencode/opencode.json https://start.telit-hackathon2026.com/files/opencode.jsonCopy
Run opencode in your project folder and switch models with /models. The file is generated from the models running right now (the default is a strong one that does not drain your budget) – download it again when new models are announced.
Other tools (Continue, Cline, Roo Code, Aider, Zed, JetBrains AI…): choose the "OpenAI compatible" provider, base URL https://api.telit-hackathon2026.com/v1, your key and a model id from the live list.

Tip for agents: keep one task in one conversation. The gateway pins your conversation to the same GPU, which remembers its beginning, so later steps are faster and use less of your limit.

5. API in your own app
Setup (the same for every language)
Create a .env file in your project (template) and add it to .gitignore:

PERUN_BASE_URL=https://api.telit-hackathon2026.com/v1
PERUN_API_KEY=sk-acNSLy66b24HDReW6-3jmgCopy
Every OpenAI library needs just two things: the base URL and the API key. The rest of the code is the same as with OpenAI.

Rust
cargo new perun-demo && cd perun-demo
cargo add reqwest --features json,blocking
cargo add serde_json dotenvyCopy
// src/main.rs
use serde_json::{json, Value};

fn main() -> Result<(), Box<dyn std::error::Error>> {
    dotenvy::dotenv().ok(); // reads PERUN_BASE_URL and PERUN_API_KEY from .env
    let base = std::env::var("PERUN_BASE_URL")?;
    let key = std::env::var("PERUN_API_KEY")?;

    let client = reqwest::blocking::Client::builder()
        .timeout(std::time::Duration::from_secs(300))
        .build()?;
    let answer: Value = client
        .post(format!("{base}/chat/completions"))
        .bearer_auth(key)
        .json(&json!({
            "model": "deepseek-v4.1-flash",
            "messages": [
                {"role": "system", "content": "Answer briefly."},
                {"role": "user", "content": "What is RAG?"}
            ]
        }))
        .send()?
        .error_for_status()?
        .json()?;
    println!("{}", answer["choices"][0]["message"]["content"].as_str().unwrap_or_default());
    Ok(())
}Copy
cargo run prints the answer. For streaming, tools and async code use the async-openai crate with a custom base URL (OpenAIConfig::new().with_api_base(base).with_api_key(key)). On 429 wait a moment and retry.

Python
pip install openai python-dotenvCopy
import os
from dotenv import load_dotenv
from openai import OpenAI

load_dotenv()
client = OpenAI(base_url=os.environ["PERUN_BASE_URL"], api_key=os.environ["PERUN_API_KEY"],
                max_retries=5, timeout=300)

answer = client.chat.completions.create(
    model="deepseek-v4.1-flash",
    messages=[
        {"role": "system", "content": "Answer briefly."},
        {"role": "user", "content": "What is RAG?"},
    ],
)
print(answer.choices[0].message.content)Copy
Streaming (the text appears gradually, recommended for longer answers):

stream = client.chat.completions.create(
    model="deepseek-v4.1-flash",
    messages=[{"role": "user", "content": "Write a short poem about Košice."}],
    stream=True,
)
for chunk in stream:
    if chunk.choices and chunk.choices[0].delta.content:
        print(chunk.choices[0].delta.content, end="", flush=True)Copy
Complete runnable example: quickstart.py.

JavaScript / TypeScript (Node.js 20+)
npm install openaiCopy
// app.mjs – run: node --env-file=.env app.mjs
import OpenAI from "openai";

const client = new OpenAI({
  baseURL: process.env.PERUN_BASE_URL,
  apiKey: process.env.PERUN_API_KEY,
  maxRetries: 5,
});

const answer = await client.chat.completions.create({
  model: "deepseek-v4.1-flash",
  messages: [{ role: "user", content: "Write a TypeScript function that removes duplicates from an array." }],
});
console.log(answer.choices[0].message.content);Copy
Complete example: quickstart.mjs.

Vercel AI SDK (Next.js, React)
npm install ai @ai-sdk/openai-compatibleCopy
// ai-sdk.mjs – run: node --env-file=.env ai-sdk.mjs
import { createOpenAICompatible } from "@ai-sdk/openai-compatible";
import { generateText } from "ai";

const perun = createOpenAICompatible({
  name: "perun",
  baseURL: process.env.PERUN_BASE_URL,
  apiKey: process.env.PERUN_API_KEY,
});

const { text } = await generateText({
  model: perun("deepseek-v4.1-flash"),
  prompt: "Suggest a name for a hackathon project about city transport.",
});
console.log(text);Copy
In Next.js call the model only in server code (Route Handler, Server Action), never from a browser component.

LangChain (Python)
pip install langchain-openai python-dotenvCopy
import os
from dotenv import load_dotenv
from langchain_openai import ChatOpenAI, OpenAIEmbeddings

load_dotenv()
llm = ChatOpenAI(model="deepseek-v4.1-flash", base_url=os.environ["PERUN_BASE_URL"],
                 api_key=os.environ["PERUN_API_KEY"], max_retries=5)
print(llm.invoke("Name three castles in eastern Slovakia.").content)

embeddings = OpenAIEmbeddings(model="bge-m3", base_url=os.environ["PERUN_BASE_URL"],
                              api_key=os.environ["PERUN_API_KEY"],
                              check_embedding_ctx_length=False)  # required for non-OpenAI models
print(len(embeddings.embed_query("Košice")))Copy
LlamaIndex (Python)
pip install llama-index-llms-openai-like llama-index-embeddings-openai-like python-dotenvCopy
import os
from dotenv import load_dotenv
from llama_index.llms.openai_like import OpenAILike
from llama_index.embeddings.openai_like import OpenAILikeEmbedding

load_dotenv()
llm = OpenAILike(model="deepseek-v4.1-flash", api_base=os.environ["PERUN_BASE_URL"],
                 api_key=os.environ["PERUN_API_KEY"], is_chat_model=True,
                 is_function_calling_model=True, context_window=262144)
print(llm.complete("Explain what a vector database is in one sentence."))

embed_model = OpenAILikeEmbedding(model_name="bge-m3", api_base=os.environ["PERUN_BASE_URL"],
                                  api_key=os.environ["PERUN_API_KEY"])
print(len(embed_model.get_text_embedding("Košice")))Copy
Other languages
Use the official OpenAI library and set the base URL and the key:

Language	Library	Setup
Java	com.openai:openai-java	OpenAIOkHttpClient.builder().baseUrl(url).apiKey(key).build()
C# / .NET	OpenAI (NuGet)	new ChatClient("deepseek-v4.1-flash", new ApiKeyCredential(key), new OpenAIClientOptions { Endpoint = new Uri(url) })
Go	github.com/openai/openai-go	openai.NewClient(option.WithBaseURL(url), option.WithAPIKey(key))
PHP	openai-php/client	OpenAI::factory()->withBaseUri(url)->withApiKey(key)->make()
anything else	HTTP	POST https://api.telit-hackathon2026.com/v1/chat/completions, header Authorization: Bearer <key>
Useful features
JSON output following a schema (reliable structured data, e.g. extracting facts from text):

import json

result = client.chat.completions.create(
    model="deepseek-v4.1-flash",
    messages=[{"role": "user", "content": "John Smith, 34, a developer from Košice."}],
    response_format={
        "type": "json_schema",
        "json_schema": {
            "name": "person",
            "schema": {
                "type": "object",
                "properties": {
                    "name": {"type": "string"},
                    "age": {"type": "integer"},
                    "city": {"type": "string"},
                },
                "required": ["name", "age", "city"],
            },
        },
    },
)
print(json.loads(result.choices[0].message.content))Copy
Tool calling (function calling) – the model decides which of your functions to call:

tools = [{
    "type": "function",
    "function": {
        "name": "weather",
        "description": "Current weather in a city",
        "parameters": {"type": "object", "properties": {"city": {"type": "string"}}, "required": ["city"]},
    },
}]
response = client.chat.completions.create(
    model="deepseek-v4.1-flash",
    messages=[{"role": "user", "content": "What is the weather in Košice?"}],
    tools=tools,
)
message = response.choices[0].message
if message.tool_calls:
    call = message.tool_calls[0]
    print(call.function.name, call.function.arguments)Copy
Embeddings (semantic search, RAG) – a model marked embeddings in the Models table:

vectors = client.embeddings.create(model="bge-m3", input=["Spiš Castle", "St. Elisabeth Cathedral"])
print(len(vectors.data), len(vectors.data[0].embedding))Copy
bge-m3 – fast, handles Slovak, vectors with 1,024 numbers. Use it to index larger amounts of documents.
qwen3-embedding-4b – more accurate but ~10× slower for indexing (vectors with 2,560 numbers). For questions, prepend Instruct: Given a question, retrieve relevant passages\nQuery:; send documents without it.
At most 8,192 tokens per text; send texts in batches (e.g. 16–64 at once). Vectors of different models cannot be mixed – after switching the model, index the data again.
Less or more thinking: models differ – reasoning_effort="low" / "high" works for some, chat_template_kwargs enable_thinking for others. Try which one makes deepseek-v4.1-flash faster:

quick = client.chat.completions.create(
    model="deepseek-v4.1-flash",
    reasoning_effort="low",  # or: extra_body={"chat_template_kwargs": {"enable_thinking": False}}
    messages=[{"role": "user", "content": "What is 17 * 23?"}],
)
print(quick.choices[0].message.content)Copy
Images (models marked understands images in the Models table) – screenshots, diagrams, photos as a URL or base64:

import base64

image = base64.b64encode(open("screenshot.png", "rb").read()).decode()
answer = client.chat.completions.create(
    model="glm-5.3-flash",
    messages=[{"role": "user", "content": [
        {"type": "text", "text": "What is in this picture?"},
        {"type": "image_url", "image_url": {"url": f"data:image/png;base64,{image}"}},
    ]}],
)
print(answer.choices[0].message.content)Copy
Deploying your app (demo, jury)
The key belongs on the server only. Your web app calls your backend, and the backend calls the API. Never put the key into browser code, a mobile app or git – anyone could misuse it and burn your limit.
If your team has an <team>/app key, use it for the deployed app and keep the personal keys for development. If it leaks, only the app key gets blocked.
Key leaked or not working? Click New key next to the key in the portal. The old key stops working immediately, the new one has the same limits and your usage carries over. The same works for the team app key – then update your deployed app and tell your teammates. A key blocked by the organisers cannot be renewed this way – write to #ai-help on Slack.
On hosting platforms (Vercel, Render, Railway, Azure, …) set PERUN_BASE_URL and PERUN_API_KEY as the project's environment variables.
The keys stop working after the hackathon. If your app should keep running, prepare a switch to another provider (change the base URL, the key and the model name).
Limits
Every key has a limit of parallel requests, requests per minute and tokens per minute.
One budget for everything: chat, coding (VS Code, OpenCode) and API count together.
Without a team you have a small personal budget (1 000 000 tokens).
In a team there is no personal cap: the team shares 100 000 000 tokens per member (a team of 5 gets five times that). So team up – working alone? Create a team just for yourself and you get the full budget at once.
Model coefficient: usage = tokens × the model's coefficient. Models that occupy more of PERUN count more, smaller ones less (e.g. 0.5×). You see the current coefficients, your usage and your team's budget at the top of this page.
Cache: prompt tokens the model already has in its cache (the same beginning of a conversation, the same system prompt) count only 10 %. Long agent sessions in one conversation are therefore cheap.
Team
In the Team box on this page:

Create a team: type its name and click Create. You are its founder.
Join a team: choose it and click Ask to join. The founder gets an e-mail and approves (or rejects) the request in the portal, then you get an e-mail. A team has at most 10 members.
The founder sees the requests and can remove a member. Everyone can Leave the team; the personal key keeps working. If the founder leaves, all remaining members can approve requests to join.
If your project is on Devpost, the organizers may put you into its team for you.
The capacity is shared by everyone. Use it reasonably and do not run endless loops or mass tests.
The content of your requests is not stored by the API, only token counts are recorded. Still, do not send personal or sensitive data to the models.

Troubleshooting
What you see	Cause	Fix
401 / Authentication Error	wrong, incomplete or blocked key	copy the whole key including sk-, without spaces or quotes; the key status is at the top of this page
400 … model / Invalid model name	typo in the model name	exactly as in the Models table, e.g. deepseek-v4.1-flash
404 Not Found	/v1 missing in the base URL or a wrong path	the base URL is https://api.telit-hackathon2026.com/v1
429 / rate limit	per-minute or parallel limit exceeded	wait a few seconds. The official OpenAI libraries retry on their own (max_retries); send fewer requests at once
budget_exceeded	without a team: your personal budget is used up; in a team: the team's budget	without a team: create or join a team on this page; in a team: write to #ai-help on Slack
403 … blocked by the organizers	the key or account was blocked (e.g. a suspected key leak)	write to #ai-help on Slack
chat: wrong password / no such account	you sign in with a different e-mail than the one the invitation went to	use the e-mail from the invitation; if that does not help, write to #ai-help on Slack
400 … maximum context length	input too long	shorten the conversation history or the documents, or use a model with a longer context (see Models)
524 / timeout after ~100 s	a very long answer without streaming	use stream=True
the first answer takes longer	long prompt or many people at once	this is normal; with streaming you see the text as it comes
503 “⏳ Model … is waking up”	the model was asleep because nobody used it, or it is just starting on PERUN – not an error	your request has woken it up. The message and the Retry-After header say when it will be ready; send it again then or use another model meanwhile
5xx or nothing works	outage	check the service status and wait a few minutes