"""Generates the field-technician demo memory (ADR 0046) with the configured LLM (PERUN).

One-off developer tool, not part of the server. The plan below is the story: who
speaks, when, in which language and what happens, with links between recordings
(the Monday briefing assigns visits, the Friday call reports on them, the
fortnightly parts order supplies them). The LLM writes each recording as a timed
transcript; the backend's own enrichment (prompt v3) then adds summary, tasks,
topics and suggested actions with the recording time, as for a live recording.

All people, companies and addresses are invented. Output:
memory/seeds/field-technician.json, loaded with
`wearable-memory-seed --file seeds/field-technician.json --shift-to-this-week`.

Run from wearable/backend:  .venv/bin/python tools/generate_field_seed.py [--only N] [--workers 4]
"""
from __future__ import annotations

import argparse
import dataclasses
import json
import sys
import uuid
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

from pydantic import BaseModel, ConfigDict, Field

from wearable_backend.llm.client import LlmEnricher
from wearable_backend.llm.config import LlmSettings
from wearable_backend.llm.models import EnrichmentRequest, TranscriptSegment

OUTPUT = Path(__file__).resolve().parents[2] / "memory" / "seeds" / "field-technician.json"
ZONE = ZoneInfo("Europe/Bratislava")
NAMESPACE = uuid.UUID("f1e1d000-0000-4000-8000-000000000000")

PERSONA = """Persona (the wearer): Marek Horváth, 34, heating and HVAC field technician at TermoServis Košice (Slovakia).
Native Russian speaker from Ukraine, lives in Košice; speaks Russian in voice notes to himself, Ukrainian with the dispatcher,
Slovak with his boss and Slovak clients, English with the parts supplier. Drives a white Ford Transit service van (KE-482 TS).
Team: Olena Kravets (dispatcher, Ukrainian), Pavol Kováč (head of service, Slovak), Dmitrij Sokolov (colleague technician, Russian).
Supplier: James Whitfield at Thermo Parts EU (English). Regular client: Hotel Dunaj, Hlavná 12 (Slovak, contact: facility manager Zuzana Bieliková),
two Viessmann Vitocrossal 300 boilers in the basement, maintained every second Thursday."""

# (date, time, language, kind, minutes, facts). Weeks start on Mondays; the newest week is 23-27 Nov 2026.
PLAN: list[tuple[str, str, str, str, float, str]] = [
    # ---- week of 19 Oct
    ("2026-10-19", "07:45", "uk", "Monday dispatch briefing with Olena", 1.5,
     "Olena gives the week: Tuesday heat pump survey at the Novák family house in Šaca, Wednesday no-heat call at Pekáreň Lipa bakery (Buderus gas boiler), Thursday Hotel Dunaj is NOT this week. Asks Marek to send photos of every finished job to the CRM the same day."),
    ("2026-10-20", "13:10", "sk", "Client visit: Novák family heat pump survey", 2.0,
     "Marek measures the house with Mr. Ján Novák: 160 m2, old gas boiler, wants an air-to-water heat pump. Marek recommends 12 kW unit, needs to check the electrical panel capacity. Promises a written quote by Friday 30 October. Mr. Novák asks if a subsidy (Zelená domácnostiam) is possible."),
    ("2026-10-21", "09:05", "ru", "Voice note after bakery repair", 1.0,
     "Pekáreň Lipa: Buderus boiler stopped with error 6A (no flame). Cleaned the ionisation electrode, replaced the ignition cable, works now. Note to self: order two spare ionisation electrodes and an ignition cable for the van; bill 1.5 hours plus parts 38 euro."),
    ("2026-10-23", "16:00", "sk", "Friday weekly report call with Pavol", 1.5,
     "Marek reports: 7 jobs this week, bakery fixed, Novák survey done, quote due next Friday. Pavol says the van is due for its 60 000 km service in November and asks Marek to book it. Pavol reminds about the end-of-month timesheets."),
    # ---- week of 26 Oct
    ("2026-10-26", "07:45", "uk", "Monday dispatch briefing with Olena", 1.5,
     "Olena: Tuesday radiator flushing at ZŠ Moldavská school (gym hall cold), Wednesday parts call with the supplier, Thursday Hotel Dunaj boiler maintenance at 9:00, Friday quote for Novák must go out. Olena reminds that the school pays only after a signed protocol."),
    ("2026-10-27", "11:30", "sk", "Client visit: ZŠ Moldavská gym radiators", 2.0,
     "With caretaker Mr. Fedor Lukáč: gym radiators are cold at the top, air and sludge. Marek bleeds them and flushes two circuits; the third needs a new thermostatic valve (Danfoss RA-N 15). Agrees to come back on Tuesday 10 November to replace the valve. Caretaker signs the protocol."),
    ("2026-10-28", "10:30", "en", "Parts order call with James (Thermo Parts EU)", 1.5,
     "Marek orders: 2 ionisation electrodes Buderus, 1 ignition cable, 1 Danfoss RA-N 15 valve, 2 Vitocrossal burner gaskets for Hotel Dunaj, 5 litres of inhibitor. James confirms delivery on Monday, says the Viessmann gaskets are back-ordered until 4 November."),
    ("2026-10-29", "09:00", "sk", "Hotel Dunaj boiler maintenance", 2.5,
     "With Zuzana Bieliková: annual-style service of boiler 1, flue gas analysis OK (CO 12 ppm), boiler 2 shows pressure drop to 0.9 bar; Marek refills to 1.6 bar and suspects the expansion vessel. Plans to check the vessel at the next visit in two weeks. Zuzana asks for the service report by email."),
    ("2026-10-30", "16:00", "sk", "Friday weekly report call with Pavol", 1.5,
     "Novák quote sent: 12 kW heat pump, 11 400 euro installed, subsidy possible. School valve on 10 November. Hotel Dunaj boiler 2 expansion vessel suspicion. Pavol approves overtime for Saturday emergency duty on 7 November. Van service still not booked."),
    # ---- week of 2 Nov
    ("2026-11-02", "07:45", "uk", "Monday dispatch briefing with Olena", 1.5,
     "Olena: parts from Thermo Parts arrived except gaskets. Tuesday van service at Ford Auto Moto Košice 8:00 (Marek finally booked it), Wednesday AC leak at office in Aupark tower (Daikin), Thursday free for paperwork. Novák family called, they accept the quote and want installation in early December."),
    ("2026-11-03", "08:05", "ru", "Voice note: van service", 1.0,
     "At Ford service: 60 000 km service, oil and filters, front brake pads worn, they replace them too. Van ready at 15:00. Note: winter tyres must be changed before 15 November, book tyre change. Cost about 420 euro, receipt for Pavol."),
    ("2026-11-04", "14:20", "sk", "Client visit: Aupark office Daikin AC leak", 1.5,
     "Office manager Ms. Petra Hudáková: indoor unit drips water in the meeting room. Condensate drain clogged; Marek cleans it and the pump. Recommends yearly cleaning contract for their 6 indoor units; she asks for an offer by 13 November."),
    ("2026-11-06", "16:00", "sk", "Friday weekly report call with Pavol", 1.5,
     "Novák accepted the quote, installation planned for 7-8 December, need to order the heat pump (Viessmann Vitocal 250-A 12 kW) by 20 November. Aupark cleaning contract offer due 13 November. Van serviced, 420 euro. Pavol: Saturday emergency duty tomorrow."),
    ("2026-11-07", "21:40", "ru", "Voice note: Saturday emergency call", 1.0,
     "Emergency at apartment block Wuppertálska 6: no heating in the whole building, circulation pump Grundfos seized. Restarted it by freeing the shaft, but it must be replaced; temporary fix. Tell Pavol Monday, order Grundfos Magna3 32-80 replacement."),
    # ---- week of 9 Nov
    ("2026-11-09", "07:45", "uk", "Monday dispatch briefing with Olena", 1.5,
     "Olena: Tuesday school valve replacement at 10:00, Wednesday parts call, Thursday Hotel Dunaj maintenance at 9:00 including expansion vessel check, Friday Aupark offer. Marek tells her about the seized pump at Wuppertálska 6; she creates an order for Grundfos Magna3 replacement next week."),
    ("2026-11-10", "10:15", "sk", "Client visit: ZŠ Moldavská valve replacement", 1.0,
     "Replaced the thermostatic valve on the third gym circuit; all radiators warm now. Caretaker Lukáč signs the protocol; the school will pay within 14 days. Lukáč asks whether the boiler room could be checked before Christmas holidays."),
    ("2026-11-11", "10:30", "en", "Parts order call with James (Thermo Parts EU)", 1.5,
     "Order: Grundfos Magna3 32-80 pump, expansion vessel Reflex 50 l as a spare for Hotel Dunaj, 2 Vitocrossal gaskets (now in stock), Daikin condensate pump. Asks for price of Viessmann Vitocal 250-A 12 kW for the Novák job; James quotes 7 850 euro net, delivery 10 working days, must be ordered by 20 November for early December."),
    ("2026-11-12", "09:00", "sk", "Hotel Dunaj boiler maintenance", 2.5,
     "Expansion vessel of boiler 2 has a failed membrane, pressure keeps dropping; Marek replaces it with the Reflex 50 l spare, pressure stable at 1.6 bar. Replaces burner gaskets on both boilers. Zuzana asks to move the next visit to 8:00 because of hotel breakfast deliveries; Marek agrees, next visit in two weeks, 26 November."),
    ("2026-11-12", "17:30", "ru", "Voice note: stock for the van", 0.8,
     "List for the van stock: 10 m copper pipe 15 mm, 20 press fittings 15 mm, 2 manometers, PTFE tape, 1 canister of inhibitor, gloves size 10, a new headlamp. Buy at Baumarkt or order from Thermo Parts."),
    ("2026-11-13", "16:00", "sk", "Friday weekly report call with Pavol", 1.5,
     "School valve done and signed, Hotel Dunaj vessel replaced, Aupark offer sent (6 units, 540 euro per year). Pavol: order the Novák heat pump next week, latest 20 November. Grundfos pump for Wuppertálska arrives Tuesday. Pavol mentions a Viessmann training on the new Vitotronic controller on 18 November."),
    # ---- week of 16 Nov
    ("2026-11-16", "07:45", "uk", "Monday dispatch briefing with Olena", 1.5,
     "Olena: Tuesday install the Grundfos pump at Wuppertálska 6 at 8:00, Wednesday Viessmann training 13:00-16:00 at the office, Thursday quote visit at Mrs. Horáková (gas boiler replacement) in Košice-Sever. Reminds Marek to order the Novák heat pump this week."),
    ("2026-11-17", "11:00", "ru", "Voice note after pump replacement", 0.8,
     "Wuppertálska 6: Grundfos Magna3 installed, system bled, all risers warm. The house manager Mr. Varga wants an invoice to the housing association. Note: tomorrow order the heat pump for Novák from James by email."),
    ("2026-11-18", "13:05", "sk", "Viessmann Vitotronic training", 2.0,
     "Trainer explains the new Vitotronic 200 controller: commissioning wizard, remote access via ViCare app, error codes F4 and F9. Marek notes that Hotel Dunaj could be connected to remote monitoring; idea to offer it to Zuzana at the next visit."),
    ("2026-11-18", "17:20", "ru", "Voice note: heat pump ordered", 0.5,
     "Ordered the Vitocal 250-A 12 kW for Novák from James by email, 7 850 euro net, delivery by 2 December. Need to ask Novák for a 30 percent deposit. Also: tyres! still not changed, book tyre change this week."),
    ("2026-11-19", "15:30", "sk", "Client visit: Horáková gas boiler quote", 1.5,
     "Mrs. Eva Horáková: 20-year-old Protherm boiler, wants a condensing boiler. Marek suggests Viessmann Vitodens 100-W 25 kW, about 3 200 euro installed, needs a new flue liner. She will decide after talking to her son; Marek sends the quote by Monday 23 November."),
    ("2026-11-20", "16:00", "sk", "Friday weekly report call with Pavol", 1.5,
     "Pump at Wuppertálska done, heat pump for Novák ordered, deposit request to send. Horáková quote due Monday. Pavol agrees to offer remote monitoring to Hotel Dunaj. Pavol warns: Novák installation needs two people on 7-8 December, Dmitrij will help."),
    ("2026-11-21", "10:10", "ru", "Voice note with Dmitrij: handover", 1.0,
     "Marek and Dmitrij discuss the Novák installation on 7-8 December: Dmitrij brings the vacuum pump and the refrigerant scales, Marek prepares the electrical part and the buffer tank. They agree to meet at the warehouse at 7:00 on 7 December."),
    # ---- week of 23 Nov
    ("2026-11-23", "07:45", "uk", "Monday dispatch briefing with Olena", 1.5,
     "Olena: Horáková quote today, Tuesday boiler room inspection at ZŠ Moldavská at 9:00 (requested before Christmas), Wednesday parts call, Thursday Hotel Dunaj at 8:00 (new time), Friday report. Novák paid the deposit. Olena asks Marek to finally book the tyre change, the forecast says snow on Thursday."),
    ("2026-11-24", "09:00", "sk", "Client visit: ZŠ Moldavská boiler room inspection", 2.0,
     "With caretaker Lukáč: two gas boilers Buderus, one burner has a cracked ignition electrode; Marek replaces it from the van stock. Safety valve on boiler 1 is dripping, needs replacement in January during the holidays. Invoice for the September valve still unpaid, Lukáč promises to check with accounting."),
    ("2026-11-25", "10:30", "en", "Parts order call with James (Thermo Parts EU)", 1.5,
     "Order: safety valve 3 bar for the school (January job), 2 Buderus ignition electrodes to restock, flue liner for the Horáková job if she accepts. James confirms the Vitocal heat pump ships on 1 December, delivery 2 December. Next call in two weeks."),
    ("2026-11-26", "08:00", "sk", "Hotel Dunaj boiler maintenance", 2.0,
     "Both boilers fine, pressure stable after the new vessel. Marek offers remote monitoring via Vitotronic and ViCare; Zuzana is interested and wants a price for the hotel management meeting on 3 December. Next maintenance in two weeks, Thursday 10 December at 8:00."),
    ("2026-11-26", "18:15", "ru", "Voice note: tyres and shopping", 0.7,
     "Tyres booked at Pneuservis Barca for Saturday 28 November at 9:00, finally. Buy for home: milk, bread, eggs, potatoes 2 kg, coffee. And a gift for Olena's birthday on 1 December, something small, flowers or chocolate."),
    ("2026-11-27", "16:00", "sk", "Friday weekly report call with Pavol", 1.5,
     "Week: Horáková quote sent (3 200 euro), school inspection done, Hotel Dunaj wants a remote monitoring price before 3 December. Novák heat pump arrives 2 December, installation 7-8 December with Dmitrij. Pavol asks for the remote monitoring offer by Tuesday 1 December and reminds about end-of-month timesheets by Monday."),
]

TRANSCRIPT_PROMPT = """You write realistic transcripts of voice recordings made with a smartwatch for a speech-to-text demo.
Write natural spoken language as a speech recogniser would output it: short sentences, fillers ("ну", "takže", "так", "okay"), no speaker labels, numbers as spoken words or digits as a recogniser would write them.
Only the wearer's side may be audible for phone calls, or both sides when the watch is near a speakerphone; meetings have several voices without labels.
Use exactly the requested language (Russian, Ukrainian, Slovak or English); names of products and places stay as they are.
Every fact given must appear in the transcript; do not add facts that contradict them. Spread the content over segments of 3 to 12 seconds with increasing start_ms/end_ms that cover the requested length.
Return only JSON matching the schema."""

LANGUAGE_NAMES = {"ru": "Russian", "uk": "Ukrainian", "sk": "Slovak", "en": "English"}


class Segments(BaseModel):
    model_config = ConfigDict(extra="forbid")
    segments: list[TranscriptSegment] = Field(min_length=3, max_length=60)


def session_id(index: int) -> str:
    return str(uuid.uuid5(NAMESPACE, f"field-technician-{index}"))


def generate(index: int, llm: LlmEnricher) -> dict:
    day, clock, language, kind, minutes, facts = PLAN[index]
    recorded_at = datetime.fromisoformat(f"{day}T{clock}").replace(tzinfo=ZONE)
    user = (
        f"{PERSONA}\n\nRecording: {kind}. Date: {recorded_at:%A %d %B %Y}, {clock}. Language: {LANGUAGE_NAMES[language]}. "
        f"Length: about {minutes} minutes ({int(minutes * 60_000)} ms).\nFacts: {facts}"
    )
    transcript, _ = llm.complete_json(TRANSCRIPT_PROMPT, user, Segments, "transcript")
    segments = sorted(transcript.segments, key=lambda s: s.start_ms)
    request = EnrichmentRequest(
        transcript=" ".join(s.text for s in segments), segments=segments, language=language, recorded_at=recorded_at,
    )
    enrichment = llm.enrich(request)
    print(f"{index:2d} {day} {clock} {language} {kind}: {len(segments)} segments, "
          f"{len(enrichment.action_items)} tasks, {len(enrichment.suggested_actions)} actions", file=sys.stderr)
    return {
        "session_id": session_id(index),
        "recorded_at": recorded_at.isoformat(),
        "language": language,
        "incomplete": False,
        "timestamps_exact": True,
        "summary": enrichment.summary,
        "action_items": [item.model_dump(mode="json") for item in enrichment.action_items],
        "tags": enrichment.topics,
        "suggested_actions": [action.model_dump(mode="json") for action in enrichment.suggested_actions],
        "kind": kind,
        "segments": [segment.model_dump(mode="json") for segment in segments],
    }


QUESTIONS = [
    ("Когда записался на шиномонтаж в Pneuservis Barca?", 31),
    ("Kedy vymenili expanznú nádobu Reflex v Hotel Dunaj?", 17),
    ("What did James say about the heat pump delivery?", 29),
]


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--workers", type=int, default=4)
    parser.add_argument("--only", type=int, nargs="*", help="Regenerate only these plan indexes, keep the rest.")
    args = parser.parse_args(argv)
    settings = LlmSettings.from_env()
    llm = LlmEnricher.from_settings(dataclasses.replace(settings, timeout_seconds=180), max_retries=2)
    existing = {}
    if args.only and OUTPUT.exists():
        existing = {s["session_id"]: s for s in json.loads(OUTPUT.read_text(encoding="utf-8"))["sessions"]}
    indexes = args.only if args.only else range(len(PLAN))
    with ThreadPoolExecutor(args.workers) as pool:
        for session in pool.map(lambda i: generate(i, llm), indexes):
            existing[session["session_id"]] = session
    sessions = [existing[session_id(i)] for i in range(len(PLAN)) if session_id(i) in existing]
    data = {
        "comment": "Invented field-technician demo memory (ADR 0046): TermoServis Košice, 19 Oct - 27 Nov 2026. "
                   "Generated by backend/tools/generate_field_seed.py with PERUN; all people and companies are fictional. "
                   "Load with --shift-to-this-week so the newest week is the current one.",
        "sessions": sessions,
        "questions": [{"question": q, "expect": session_id(i)} for q, i in QUESTIONS if session_id(i) in existing],
    }
    OUTPUT.write_text(json.dumps(data, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
    print(f"Wrote {len(sessions)} session(s) to {OUTPUT}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
