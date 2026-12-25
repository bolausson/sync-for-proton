package me.proton.sync.calendar.golden

import me.proton.sync.crypto.CalendarDecryptor

/**
 * The iCalendar texts and rules of [IcalGoldenTest] (B-141): what real calendars hold, and what they should not. Made-up names, addresses at
 * example.test only. A case is found by its name in the golden file, so one is never renamed, and a new one needs its own file: ical4j 3.2.14's
 * results cannot be had for it any more.
 */
internal object IcalGoldenCorpus {

    /** One text as the app hands it to ical4j; [backup]: it goes through the backup too. */
    class Text(val name: String, val ics: String, val backup: Boolean = true)

    private val STAMP = "DTSTAMP:20260101T100000Z"
    private val START = "DTSTART;TZID=Europe/Berlin:20260615T120000"
    private val END = "DTEND;TZID=Europe/Berlin:20260615T130000"

    /** An event of [lines] as CalendarDecryptor.mergeParts gives one: two parts, the second repeating UID and DTSTAMP, as Proton stores them. */
    private fun merged(name: String, vararg lines: String): Text {
        fun part(body: List<String>) = (listOf("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//t//t//EN", "BEGIN:VEVENT", "UID:$name@example.test", STAMP) + body +
            listOf("END:VEVENT", "END:VCALENDAR")).joinToString("\r\n")
        val (signed, other) = lines.toList().partition { l -> SIGNED.any { l.startsWith(it) } }
        return Text(name, CalendarDecryptor.mergeParts(listOf(part(signed), part(other)), "$name@example.test"))
    }

    private val SIGNED = listOf("DTSTART", "DTEND", "RRULE", "RDATE", "EXDATE", "RECURRENCE-ID", "SEQUENCE", "ORGANIZER")

    /** An external calendar's text rebuilt from its clear parts (CalendarSyncAdapter.buildExternalEventICal): CRLF, no PRODID, no last line break. */
    private fun external(name: String, vararg lines: String) = Text(
        "external $name",
        (listOf("BEGIN:VCALENDAR", "VERSION:2.0", "BEGIN:VEVENT", "UID:$name@example.test", STAMP) + lines + listOf("END:VEVENT", "END:VCALENDAR")).joinToString("\r\n")
    )

    private fun raw(name: String, text: String) = Text("raw $name", text)

    private val VALUES = listOf(
        "20260615T120000", "20260615T120000Z", "20260615", "20260329T023000", "20261025T023000", "20260308T023000", "20261101T013000", "20260615T1200",
        "2026-06-15T12:00:00Z", "2026-06-15", "20260615T250000", "20260631T120000", "20260231", "20260615T120000+0200", "", "  20260615T120000  ", "never", "19000101T000000",
        "19000101", "99991231T235959", "99991231", "00010101T000000", "20260615T240000", "20260615T235960", "20260615t120000z", "20260615T120000.000Z", "20260615 120000",
        "20260615T120000,20260616T120000", "16010101T000000", "19700101T000000Z"
    )
    private val PARAMS = listOf(
        "", ";TZID=Europe/Berlin", ";VALUE=DATE", ";VALUE=DATE-TIME", ";TZID=Nowhere/Land", ";TZID=Europe/Amsterdam", ";VALUE=DATE;TZID=Europe/Berlin",
        ";VALUE=DATE-TIME;TZID=America/New_York", ";X-VOBJ-ORIGINAL-TZID=Europe/Paris;TZID=\"Europe/Paris\""
    )

    val ZONES = listOf(
        "Europe/Berlin", "Europe/Amsterdam", "Europe/Kiev", "Europe/Kyiv", "America/New_York", "America/Yellowknife", "America/Asuncion", "America/Mexico_City", "America/Sao_Paulo",
        "Asia/Kolkata", "Asia/Calcutta", "Asia/Almaty", "Asia/Kathmandu", "Asia/Tehran", "Africa/Cairo", "Africa/Casablanca", "Antarctica/Troll", "Antarctica/Vostok", "Pacific/Apia",
        "Pacific/Midway", "Pacific/Kiritimati", "Australia/Lord_Howe", "UTC", "GMT", "Etc/UTC", "Etc/GMT+5", "Etc/GMT-14", "EST5EDT", "EST", "CET", "Z", "utc", "europe/berlin",
        "W. Europe Standard Time", "Eastern Standard Time", "India Standard Time", "GMT Standard Time", "Romance Standard Time", "Greenwich Mean Time",
        "(UTC+01:00) Amsterdam, Berlin, Bern, Rome, Stockholm, Vienna", "\"(UTC+01:00) Amsterdam, Berlin, Bern, Rome, Stockholm, Vienna\"", "(GMT-05.00) Eastern Time (US & Canada)",
        "\"(UTC-05:00) Eastern Time (US & Canada)\"", "Customized Time Zone", "Nowhere/Land", "/freeassociation.sourceforge.net/Europe/Berlin",
        "/freeassociation.sourceforge.net/Tzfile/Europe/Berlin", "/mozilla.org/20050126_1/Europe/Berlin", "/citadel.org/20210210_1/Europe/Paris", "tzone://Microsoft/Utc",
        "tzone://Microsoft/Custom", "UTC+2", "GMT+0200", "+02:00", "\"Europe/Berlin\"", "\"\"", "", " ", " Europe/Berlin", "Europe/Berlin ", "Europe", "Europe/Berlin-1", "../Europe/Berlin", "US/Pacific", "Singapore"
    )

    private fun times(): List<Text> = VALUES.withIndex().flatMap { (i, value) ->
        PARAMS.withIndex().map { (j, param) -> merged("start $i.$j", "DTSTART$param:$value", "SUMMARY:Start") }
    } + VALUES.withIndex().flatMap { (i, value) ->
        listOf("", ";TZID=Europe/Berlin", ";VALUE=DATE").withIndex().flatMap { (j, param) ->
            listOf(
                merged("end $i.$j", START, "DTEND$param:$value"),
                merged("end of day $i.$j", "DTSTART;VALUE=DATE:20260615", "DTEND$param:$value"),
                merged("exdate $i.$j", START, END, "RRULE:FREQ=DAILY", "EXDATE$param:$value", "EXDATE;TZID=Europe/Berlin:20260617T120000,20260618T120000"),
                merged("exdate of days $i.$j", "DTSTART;VALUE=DATE:20260615", "RRULE:FREQ=DAILY", "EXDATE$param:$value"),
                merged("rdate $i.$j", START, END, "RDATE$param:$value", "RDATE;TZID=Europe/Berlin:20260617T120000,20260618T120000"),
                merged("rdate of days $i.$j", "DTSTART;VALUE=DATE:20260615", "RDATE$param:$value"),
                merged("original $i.$j", START, END, "RECURRENCE-ID$param:$value"),
            )
        }
    }

    private fun zones(): List<Text> = ZONES.withIndex().flatMap { (i, zone) ->
        listOf(
            merged(
                "zone $i", "DTSTART;TZID=$zone:20260715T120000", "DTEND;TZID=$zone:20260715T133000", "RRULE:FREQ=WEEKLY;BYDAY=WE", "EXDATE;TZID=$zone:20260722T120000,20261104T120000",
                "RDATE;TZID=$zone:20260716T120000", "SUMMARY:Zone"
            ),
            merged("zone $i in winter", "DTSTART;TZID=$zone:20150114T120000", "RECURRENCE-ID;TZID=$zone:20150115T080000", "SUMMARY:Zone"),
        )
    }

    private fun lengths(): List<Text> = listOf(
        "PT1H", "P1D", "P2W", "P1DT2H", "PT90M", "P1W2D", "PT0S", "-PT15M", "+PT15M", "P", "PT", "P1Y", "P1M", "1H", "", "PT1H30M15S", "P15DT5H0M20S", "P1DT", "pt1h", "PT1.5H", "P7D", "PT36H", "P0D"
    ).withIndex().flatMap { (i, d) ->
        listOf(
            merged("length $i", START, "DURATION:$d"), merged("length of days $i", "DTSTART;VALUE=DATE:20260328", "DURATION:$d"),
            merged("length of a series $i", START, "DURATION:$d", "RRULE:FREQ=DAILY;COUNT=5", "EXDATE;TZID=Europe/Berlin:20260616T120000"),
            merged("length alone $i", "DURATION:$d"),
            merged("alarm $i", START, "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:$d", "DESCRIPTION:Soon", "END:VALARM"),
            merged("alarm before $i", START, "BEGIN:VALARM", "ACTION:EMAIL", "TRIGGER;RELATED=START:-$d", "SUMMARY:Soon", "DESCRIPTION:Soon", "ATTENDEE:mailto:ada@example.test", "END:VALARM"),
        )
    } + listOf(
        merged("length and end", START, END, "DURATION:PT3H"),
        merged("length over the clock change", "DTSTART;TZID=Europe/Berlin:20260328T120000", "DURATION:P1D"),
        merged("length of a day over the clock change", "DTSTART;TZID=America/New_York:20261031T120000", "DURATION:P1DT1H", "RRULE:FREQ=WEEKLY"),
        merged("no end", START), merged("no end of day", "DTSTART;VALUE=DATE:20260615"), merged("no start", "SUMMARY:No start"), merged("end alone", END),
        merged("no start, a rule", "RRULE:FREQ=DAILY", "EXDATE:20260615T120000Z"), merged("end before start", START, "DTEND;TZID=Europe/Berlin:20260615T110000", "RRULE:FREQ=DAILY"),
        merged("two zones", START, "DTEND;TZID=America/New_York:20260615T130000"), merged("two starts", START, "DTSTART;TZID=Europe/Berlin:20260616T120000", "DTSTART;VALUE=DATE:20260617"),
    )

    private fun dates(): List<Text> = listOf(
        merged("period", START, END, "RDATE;VALUE=PERIOD:20260616T100000Z/PT1H,20260617T100000Z/20260617T120000Z"),
        merged("period in a zone", START, END, "RDATE;VALUE=PERIOD;TZID=Europe/Berlin:20260616T100000/PT1H,20260617T100000/20260617T120000", "RRULE:FREQ=WEEKLY"),
        merged("period without VALUE", START, END, "RDATE:20260616T100000Z/PT1H"),
        merged("period, floating", "DTSTART:20260615T120000", "RDATE;VALUE=PERIOD:20260616T100000/PT1H"),
        merged("period, broken", START, "RDATE;VALUE=PERIOD:20260616T100000Z"),
        merged("period of days", "DTSTART;VALUE=DATE:20260615", "RDATE;VALUE=PERIOD:20260616T100000Z/P1D"),
        merged("dates in a zone", START, END, "RDATE;TZID=America/New_York:20260616T080000,20261101T013000,20260308T023000"),
        merged("dates twice", START, END, "RRULE:FREQ=DAILY", "EXDATE;TZID=Europe/Berlin:20260616T120000", "EXDATE;TZID=Europe/Berlin:20260616T120000", "EXDATE:20260616T100000Z"),
        merged("dates with blanks", START, END, "RRULE:FREQ=DAILY", "EXDATE;TZID=Europe/Berlin:20260616T120000, 20260617T120000 ,,20260618T120000,"),
        merged("dates mixed", START, END, "RRULE:FREQ=DAILY", "EXDATE:20260616T100000Z,20260617T120000", "EXDATE:20260618T120000,20260619T100000Z"),
        merged("dates, one bad", START, END, "RRULE:FREQ=DAILY", "EXDATE;TZID=Europe/Berlin:20260616T120000,never"),
        merged("local midnights", "DTSTART;VALUE=DATE:20261130", "RRULE:FREQ=DAILY", "EXDATE;TZID=Europe/Berlin:20261201T000000", "RDATE;TZID=Europe/Berlin:20270101T000000", "EXDATE:20261203T230000Z"),
        merged("many dates", START, END, "RRULE:FREQ=DAILY", "EXDATE;TZID=Europe/Berlin:" + (1..60).joinToString(",") { "2026%02d%02dT120000".format(java.util.Locale.ROOT, 7 + it / 30, 1 + it % 28) }),
        merged("original of days", "DTSTART;VALUE=DATE:20260616", "RECURRENCE-ID;VALUE=DATE:20260615"),
        merged("original and later", START, "RECURRENCE-ID;TZID=Europe/Berlin;RANGE=THISANDFUTURE:20260614T120000"),
        merged("original UTC", START, "RECURRENCE-ID:20260614T100000Z", "RECURRENCE-ID:20260613T100000Z"),
        merged("rule excluded", START, END, "RRULE:FREQ=DAILY", "EXRULE:FREQ=WEEKLY;COUNT=2;BYDAY=TU"),
        merged("two rules", START, END, "RRULE:FREQ=DAILY;COUNT=3", "RRULE:FREQ=WEEKLY"),
        merged("rule with parameters", START, "RRULE;X-A=1:FREQ=DAILY;UNTIL=20260620T100000Z"),
        merged("no rule text", START, "RRULE:"),
    )

    private val LONG = "All work and no play makes a long line. ".repeat(60).trim()

    private fun texts(): List<Text> = listOf(
        "Lunch", "Lunch\\, then a walk\\; perhaps", "Line one\\nLine two\\NLine three", "Back\\\\slash \\\\n not a break", "Quote \" and 'single'", "Trailing backslash\\", "Unknown \\x escape \\t \\: \\\"",
        "Unescaped, comma; semicolon: colon", "\u00dcmlaut \u00df \u0130\u0131 \u0627\u0644\u0639\u0631\u0628\u064a\u0629 \u05e9\u05dc\u05d5\u05dd", "Party \uD83C\uDF89 family \uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67 flag \uD83C\uDDE9\uD83C\uDDEA", LONG,
        "\uD83C\uDF84".repeat(80), "", " ", "  spaces  around  ", "%20percent%41", "BEGIN:VEVENT", "END:VEVENT", "a\tb", "=E4=20quoted", "<b>bold</b> &amp; &lt;", "https://example.test/a?b=c&d=e,f;g", "\\n", "\\\\", "\\,\\;",
        "Zero\u0000byte", "Control\u0001char", "Soft\u00adhyphen\u200bzero\u2028line\u2029para\u0085next", "No\u00a0break", "a^nb^^c^'d"
    ).withIndex().flatMap { (i, t) ->
        listOf(merged("text $i", START, END, "SUMMARY:$t", "DESCRIPTION:$t", "LOCATION:$t", "COMMENT:$t", "CATEGORIES:$t"), external("text $i", START, "SUMMARY;LANGUAGE=en:$t", "DESCRIPTION:$t", "X-NOTE:$t"))
    } + listOf(
        merged("no text", START), merged("two titles", START, "SUMMARY:One", "SUMMARY:Two", "LOCATION:Here", "LOCATION:There"),
        merged("title with parameters", START, "SUMMARY;ALTREP=\"cid:part1@example.test\";LANGUAGE=de:Titel", "DESCRIPTION;ALTREP=\"data:text/html,%3Cp%3Ehi%3C%2Fp%3E\":Hi"),
        merged("title, quoted-printable", START, "SUMMARY;ENCODING=QUOTED-PRINTABLE;CHARSET=UTF-8:M=C3=BCll", "DESCRIPTION;ENCODING=BASE64:TcO8bGw="),
        merged("title, X-", START, "X-ALT-DESC;FMTTYPE=text/html:<p>hi\\, there</p>", "X-PM-CONFERENCE-ID;X-PM-PROVIDER=2:abc-def", "X-PM-CONFERENCE-URL;X-PM-HOST=ada@example.test:https://example.test/j/1"),
        merged("title in small letters", "dtstart;tzid=Europe/Berlin:20260615T120000", "summary:Small", "Description:Mixed"),
        merged("title broken over lines", START, "DESCRIPTION:Flight\nFrom: here\n\nDeparts: soon\nDuration: 2h"),
    )

    private fun fields(): List<Text> = listOf("CONFIRMED", "TENTATIVE", "CANCELLED", "confirmed", "Tentative", "NEEDS-ACTION", "DRAFT", "X-OTHER", "", " CONFIRMED ").withIndex().map { (i, v) -> merged("status $i", START, "STATUS:$v") } +
        listOf("OPAQUE", "TRANSPARENT", "transparent", "TRANSPARENT-NOCONFLICT", "", "FREE").withIndex().map { (i, v) -> merged("transp $i", START, "TRANSP:$v") } +
        listOf("0", "7", "-1", "2147483647", "2147483648", "1.5", "", "x", " 3 ", "007").withIndex().map { (i, v) -> merged("sequence $i", START, "SEQUENCE:$v") } +
        listOf("red", "RED", "#FF0000", "", "turquoise", "notacolour").withIndex().map { (i, v) -> merged("color $i", START, "COLOR:$v") } +
        listOf("5", "10", "HIGH", "", "-1").withIndex().map { (i, v) -> merged("priority $i", START, "PRIORITY:$v") } +
        listOf("37.386013;-122.082932", "37,386013;-122,082932", "", ";", "x;y", "1").withIndex().map { (i, v) -> merged("geo $i", START, "GEO:$v") } +
        listOf("https://example.test/a b", "https://example.test/\u00fc", "example.test", "", "mailto:ada@example.test", "https://example.test/%zz", "http://[broken").withIndex().map { (i, v) -> merged("url $i", START, "URL:$v") } +
        listOf("20260101T000000Z", "20260101T000000", "20260101", "", "never", "20260101T000000Z ").withIndex().flatMap { (i, v) ->
            listOf(merged("created $i", START, "CREATED:$v"), merged("changed $i", START, "LAST-MODIFIED:$v"), external("stamp $i", START, "DTSTAMP:$v"))
        } +
        listOf(
            merged("class", START, "CLASS:PRIVATE", "TRANSP:OPAQUE"), merged("class X", START, "CLASS:X-SECRET"), merged("two statuses", START, "STATUS:TENTATIVE", "STATUS:CONFIRMED"),
            merged("categories", START, "CATEGORIES:Work,Home\\, sweet,", "CATEGORIES:Third", "RESOURCES:Projector,Room"),
            merged("related", START, "RELATED-TO;RELTYPE=PARENT:parent@example.test", "CONTACT:Ada\\, 555", "REQUEST-STATUS:2.0;Success"),
            merged("attach", START, "ATTACH;FMTTYPE=application/pdf:https://example.test/a.pdf", "ATTACH;VALUE=BINARY;ENCODING=BASE64:TcO8bGw=", "ATTACH;VALUE=BINARY;ENCODING=BASE64:not base64!"),
            merged("attach, bad", START, "ATTACH:https://example.test/a b.pdf", "ATTACH;FILENAME=\"a b.pdf\":cid:x"),
            merged("conference", START, "CONFERENCE;VALUE=URI;FEATURE=VIDEO;LABEL=\"Join, now\":https://example.test/j/1", "IMAGE;VALUE=URI;DISPLAY=BADGE:https://example.test/i.png"),
            merged("unknown property", START, "FOO:bar", "FOO-BAR;BAZ=1:x", "X-:empty name", "X-1;A=\"b;c:d,e\":v", "X-MULTI;A=1,2;A=3:v", "X-NOVALUE:"),
            merged("odd parameters", "DTSTART;TZID=Europe/Berlin;X-A=\"q\";X-B=:20260615T120000", "SUMMARY;X-EMPTY=:One", "LOCATION;X-Q=\"a^nb\":There", "DESCRIPTION;=x:odd"),
            merged("unquoted comma", START, "SUMMARY;X-A=a,b;LANGUAGE=en:One"),
            merged("same twice", START, START, END, END, "SUMMARY:One", "SUMMARY:One", "X-A:1", "X-A:1", "COMMENT:c", "COMMENT:c", "STATUS:CONFIRMED", "STATUS:CONFIRMED", "SEQUENCE:1", "SEQUENCE:2"),
            merged("identity", START, "SEQUENCE:4", "RECURRENCE-ID;TZID=Europe/Berlin:20260615T120000", "UID:other@example.test"),
            external("no uid", START, "UID:", "SUMMARY:x"),
        )

    private fun people(): List<Text> = listOf(
        "ORGANIZER;CN=Ada Example:mailto:ada@example.test", "ORGANIZER;CN=\"Example, Ada\":mailto:ada@example.test", "ORGANIZER:MAILTO:ada@example.test", "ORGANIZER:ada@example.test", "ORGANIZER:",
        "ORGANIZER;CN=:mailto:ada@example.test", "ORGANIZER:invalid:nomail", "ORGANIZER;EMAIL=ada@example.test:urn:uuid:1234", "ORGANIZER:mailto:ada example@example.test", "ORGANIZER:mailto:\u00e4da@example.test",
        "ORGANIZER:mailto:ada+tag@example.test", "ORGANIZER;SENT-BY=\"mailto:bob@example.test\";CN=Ada:mailto:ada@example.test", "ORGANIZER:mailto:<ada@example.test>", "ORGANIZER;CN=Ada:mailto:", "ORGANIZER:/o=Example/cn=ada",
        "ORGANIZER;CN=\u0130zmir \uD83C\uDF89:mailto:Ada@Example.test", "ORGANIZER;CN='Ada':'mailto:ada@example.test'", "ORGANIZER:mailto:ada%40example.test", "ORGANIZER:http://example.test/ada", "ORGANIZER;CN=^'Ada^' ^n Two:mailto:ada@example.test"
    ).withIndex().flatMap { (i, line) ->
        listOf(merged("organizer $i", START, line), merged("guest $i", START, line.replaceFirst("ORGANIZER", "ATTENDEE"), "ATTENDEE;CN=Bob:mailto:bob@example.test"))
    } + listOf(
        "ROLE=CHAIR", "ROLE=REQ-PARTICIPANT", "ROLE=OPT-PARTICIPANT", "ROLE=NON-PARTICIPANT", "ROLE=opt-participant", "ROLE=X-BOSS", "ROLE=", "PARTSTAT=ACCEPTED", "PARTSTAT=DECLINED", "PARTSTAT=TENTATIVE", "PARTSTAT=NEEDS-ACTION",
        "PARTSTAT=accepted", "PARTSTAT=DELEGATED;DELEGATED-TO=\"mailto:cleo@example.test\"", "PARTSTAT=X-MAYBE", "PARTSTAT=", "RSVP=TRUE;X-PM-TOKEN=ABCDEF0123456789abcdef0123456789abcdef01", "X-PM-TOKEN=abc", "X-PM-TOKEN=\"abc\"",
        "CUTYPE=INDIVIDUAL;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION;RSVP=TRUE;CN=ada@example.test;X-NUM-GUESTS=0", "CUTYPE=ROOM;CN=Room 1", "CUTYPE=X-CAR", "RSVP=yes", "RSVP=true", "RSVP=", "MEMBER=\"mailto:a@example.test\",\"mailto:b@example.test\"",
        "DELEGATED-FROM=\"mailto:c@example.test\"", "DIR=\"ldap://example.test/ada\"", "DIR=not a uri", "LANGUAGE=de-CH", "SCHEDULE-AGENT=CLIENT", "SCHEDULE-AGENT=NONE;SCHEDULE-STATUS=2.0", "SENT-BY=\"mailto:bob@example.test\"", "SENT-BY=bob",
        "CN=\"\"", "CN=\"Ada; Example: one\"", "CN=Ada;CN=Two", "EMAIL=ada@example.test", "EMAIL=no address", "X-A", "X-A=1;X-A=2"
    ).withIndex().map { (i, p) -> merged("guest with $i", START, "ORGANIZER:mailto:org@example.test", "ATTENDEE;$p:mailto:ada@example.test", "ATTENDEE:mailto:ADA@example.test") } + listOf(
        merged("many guests", START, *(1..40).map { "ATTENDEE;CN=Guest $it;ROLE=REQ-PARTICIPANT;PARTSTAT=ACCEPTED;X-PM-TOKEN=%040x:mailto:guest$it@example.test".format(java.util.Locale.ROOT, it) }.toTypedArray())
    )

    private fun alarms(): List<Text> = listOf(
        listOf("ACTION:DISPLAY", "TRIGGER:-PT15M", "DESCRIPTION:Reminder"), listOf("ACTION:EMAIL", "TRIGGER:-P1D", "SUMMARY:s", "DESCRIPTION:d", "ATTENDEE:mailto:ada@example.test"), listOf("ACTION:AUDIO", "TRIGGER:-PT5M", "ATTACH:https://example.test/bell.wav"),
        listOf("ACTION:display", "TRIGGER:PT0S"), listOf("TRIGGER:-PT15M"), listOf("ACTION:DISPLAY"), listOf("ACTION:DISPLAY", "TRIGGER;VALUE=DATE-TIME:20260615T080000Z"), listOf("ACTION:DISPLAY", "TRIGGER:20260615T080000Z"),
        listOf("ACTION:DISPLAY", "TRIGGER;VALUE=DURATION:-PT30M"), listOf("ACTION:DISPLAY", "TRIGGER;RELATED=END:-PT30M"), listOf("ACTION:DISPLAY", "TRIGGER:"), listOf("ACTION:DISPLAY", "TRIGGER:soon"), listOf("ACTION:NONE", "TRIGGER;VALUE=DATE-TIME:19760401T005545Z"),
        listOf("ACTION:X-POPUP", "TRIGGER:-PT15M"), listOf("ACTION:PROCEDURE", "TRIGGER:-PT15M", "ATTACH:x"), listOf("ACTION:DISPLAY", "TRIGGER:-P1W", "REPEAT:3", "DURATION:PT5M"), listOf("ACTION:DISPLAY", "TRIGGER:-P0DT0H15M0S", "X-WR-ALARMUID:A", "UID:A"),
        listOf("ACTION:", "TRIGGER:-PT15M"), listOf("ACTION:DISPLAY", "TRIGGER:-PT15M", "TRIGGER:-PT30M"), listOf("ACTION:DISPLAY", "TRIGGER;VALUE=DATE-TIME:20260615T080000"), listOf("ACTION:DISPLAY", "TRIGGER:-PT15M", "BEGIN:X-IN", "X-A:1", "END:X-IN")
    ).withIndex().map { (i, lines) -> merged("valarm $i", START, "SUMMARY:Alarmed", "BEGIN:VALARM", *lines.toTypedArray(), "END:VALARM", "LOCATION:After") } + listOf(
        merged("two valarms", START, "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:-PT15M", "END:VALARM", "BEGIN:VALARM", "ACTION:EMAIL", "TRIGGER:-PT1H", "END:VALARM"),
        merged("an open valarm", START, "BEGIN:VALARM", "ACTION:DISPLAY"),
        merged("a zone inside", START, "BEGIN:VTIMEZONE", "TZID:Europe/Berlin", "BEGIN:STANDARD", "DTSTART:19701025T030000", "TZOFFSETFROM:+0200", "TZOFFSETTO:+0100", "END:STANDARD", "END:VTIMEZONE", "SUMMARY:After"),
        merged("another component inside", START, "BEGIN:X-THING", "SUMMARY:Inner", "END:X-THING", "SUMMARY:After"), merged("a task inside", START, "BEGIN:VTODO", "SUMMARY:Inner", "END:VTODO", "SUMMARY:After"),
    )

    private fun lines(): List<Text> {
        val event = "UID:raw@example.test\r\n$STAMP\r\n$START\r\n"
        fun cal(body: String) = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\n$body\r\nEND:VCALENDAR\r\n"
        fun one(body: String) = cal("BEGIN:VEVENT\r\n$event$body\r\nEND:VEVENT")
        return listOf(
            raw("empty", ""), raw("blank", " \r\n"), raw("no calendar", "BEGIN:VEVENT\r\n${event}END:VEVENT\r\n"), raw("nothing in it", cal("X-A:1")), raw("byte order mark", "\uFEFF" + one("SUMMARY:One")), raw("leading blank lines", "\r\n\r\n" + one("SUMMARY:One")),
            raw("cut off", "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\n${event}SUMMARY:On"), raw("cut off after the event", "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\n${event}END:VEVENT\r\n"), raw("no last line break", one("SUMMARY:One").trimEnd()),
            raw("line feeds", one("SUMMARY:One").replace("\r\n", "\n")), raw("carriage returns", one("SUMMARY:One").replace("\r\n", "\r")), raw("lone carriage return in a value", one("SUMMARY:One\rTwo")), raw("doubled line breaks", one("SUMMARY:One").replace("\r\n", "\r\n\r\n")),
            raw("doubled carriage returns", one("SUMMARY:One").replace("\r\n", "\r\r\n")), raw("folded", one("SUMMARY:One long\r\n  title\r\n\t with a tab\r\nDESC\r\n RIPTION:folded name")), raw("folded with line feeds", one("SUMMARY:One\n  two\n\tthree")), raw("fold of nothing", one("SUMMARY:One\r\n \r\n two")),
            raw("a line without a colon", one("SUMMARY:One\r\njust some words\r\nLOCATION:Here")), raw("a line of a name", one("SUMMARY:One\r\nLOCATION")), raw("a line with an empty name", one(":value\r\nSUMMARY:One")), raw("a blank before the name", one("SUMMARY :One")),
            raw("an unclosed quote", one("SUMMARY;X-A=\"open:One\r\nLOCATION:Here")), raw("a quote in the value", one("SUMMARY:\"One\r\nLOCATION:Here\"")), raw("a stray END", one("END:VALARM\r\nSUMMARY:One")), raw("small letters", one("SUMMARY:One").lowercase()),
            raw("begin in small letters", one("SUMMARY:One").replace("BEGIN", "begin").replace("END:", "end:")), raw("blanks behind the component", one("SUMMARY:One").replace("VEVENT", "VEVENT ")), raw("two calendars", one("SUMMARY:One") + one("SUMMARY:Two")),
            raw("text behind the calendar", one("SUMMARY:One") + "trailing\r\n"), raw("two events", cal("BEGIN:VEVENT\r\n${event}SUMMARY:One\r\nEND:VEVENT\r\nBEGIN:VEVENT\r\n${event}SUMMARY:Two\r\nEND:VEVENT")), raw("a task", cal("BEGIN:VTODO\r\nUID:t\r\nSUMMARY:One\r\nEND:VTODO")),
            raw("a task and an event", cal("BEGIN:VTODO\r\nUID:t\r\nDUE:20260615T120000\r\nEND:VTODO\r\nBEGIN:VEVENT\r\n${event}END:VEVENT")), raw("a component of its own", cal("BEGIN:X-ONE\r\nX-A:1\r\nEND:X-ONE\r\nBEGIN:VEVENT\r\n${event}END:VEVENT")), raw("an alarm beside", cal("BEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER:-PT1M\r\nEND:VALARM\r\nBEGIN:VEVENT\r\n${event}END:VEVENT")),
            raw("a zone beside", cal("BEGIN:VTIMEZONE\r\nTZID:Europe/Berlin\r\nBEGIN:STANDARD\r\nDTSTART:19701025T030000\r\nTZOFFSETFROM:+0200\r\nTZOFFSETTO:+0100\r\nEND:STANDARD\r\nEND:VTIMEZONE\r\nBEGIN:VEVENT\r\n${event}END:VEVENT")),
            raw("a very long line", one("SUMMARY:" + "x".repeat(70_000))), raw("a very long unbroken emoji line", one("DESCRIPTION:" + "\uD83C\uDF84".repeat(9_000))), raw("many lines", one((1..800).joinToString("\r\n") { "X-LINE-$it:value $it" })), raw("nested deep", one("BEGIN:X-A\r\n".repeat(15) + "END:X-A\r\n".repeat(15) + "SUMMARY:One")),
            raw("no version", "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\n${event}END:VEVENT\r\nEND:VCALENDAR\r\n"), raw("method", cal("METHOD:REQUEST\r\nCALSCALE:GREGORIAN\r\nX-WR-TIMEZONE:Europe/Paris\r\nBEGIN:VEVENT\r\n${event}END:VEVENT")), raw("properties behind the event", cal("BEGIN:VEVENT\r\n${event}END:VEVENT\r\nMETHOD:REQUEST")),
            raw("control characters", one("SUM\u0001MARY:One\u0002\r\n\u0007LOCATION:Here")), raw("an empty event", cal("BEGIN:VEVENT\r\nEND:VEVENT")), raw("equals in the value", one("SUMMARY:a=b;c=\"d\":e")), raw("value of colons", one("SUMMARY:::")),
        )
    }

    private fun external(): List<Text> = listOf(
        external("day", "DTSTART;VALUE=DATE:20260615", "DTEND;VALUE=DATE:20260616", "SUMMARY:(External event)"), external("times", "DTSTART:20260615T100000Z", "DTEND:20260615T110000Z", "SUMMARY:(External event)"),
        external("outlook", "DTSTART;TZID=\"W. Europe Standard Time\":20260615T120000", "DTEND;TZID=\"W. Europe Standard Time\":20260615T130000", "SUMMARY;LANGUAGE=de-DE:Besprechung", "X-MICROSOFT-CDO-BUSYSTATUS:BUSY", "X-MICROSOFT-CDO-IMPORTANCE:1", "CLASS:PUBLIC"),
        external("folded part", "DTSTART:20260615T100000Z", "DESCRIPTION:A line that was", "folded once"), external("repeated uid", "UID:other@example.test", "DTSTAMP:20250101T000000Z", START),
        external("no start", "SUMMARY:x"), external("proton", START, END, "SEQUENCE:0", "RRULE:FREQ=WEEKLY;BYDAY=MO;WKST=SU;UNTIL=20261231T225959Z", "EXDATE;TZID=Europe/Berlin:20260622T120000", "ORGANIZER;CN=ada@example.test:mailto:ada@example.test", "STATUS:CONFIRMED", "TRANSP:OPAQUE"),
    )

    /** Every text. Among them many whose times are not RFC 5545's: only those keep ical4j's times on the phone. */
    val texts: List<Text> by lazy {
        (times() + zones() + lengths() + dates() + texts() + fields() + people() + alarms() + lines() + external()).also { all -> check(all.map { it.name }.toSet().size == all.size) { "a name twice" } }
    }

    val STARTS = listOf("DTSTART;TZID=Europe/Berlin:20260105T090000", "DTSTART;VALUE=DATE:20240229", "DTSTART:20260131T233000Z", "DTSTART;TZID=America/New_York:20261031T013000", "DTSTART;TZID=Asia/Kolkata:19991231T003000")

    /** Rules without their "RRULE:": every part, alone and with others, good and bad. */
    val rules: List<String> by lazy {
        val freqs = listOf("YEARLY", "MONTHLY", "WEEKLY", "DAILY", "HOURLY")
        val parts = listOf(
            "BYMONTH=1", "BYMONTH=2,12", "BYWEEKNO=1", "BYWEEKNO=20,53", "BYWEEKNO=-1", "BYYEARDAY=1,100,366", "BYYEARDAY=-1", "BYMONTHDAY=15", "BYMONTHDAY=29,30,31", "BYMONTHDAY=-1", "BYMONTHDAY=-31,1", "BYDAY=MO", "BYDAY=MO,WE,FR", "BYDAY=SA,SU",
            "BYDAY=1MO", "BYDAY=-1FR", "BYDAY=5TU", "BYDAY=2TH,-2TH", "BYHOUR=9", "BYHOUR=0,12,23", "BYMINUTE=0,30", "BYSECOND=0,59", "BYDAY=MO,TU,WE,TH,FR;BYSETPOS=-1", "BYDAY=MO,TU,WE,TH,FR;BYSETPOS=1,-1", "BYMONTHDAY=13;BYDAY=FR",
            "BYMONTH=2;BYMONTHDAY=29", "BYMONTH=11;BYDAY=TU;BYMONTHDAY=2,3,4,5,6,7,8", "BYMONTH=3;BYDAY=-1SU", "BYMONTH=1;BYDAY=2MO", "BYWEEKNO=20;BYDAY=MO", "BYYEARDAY=200;BYDAY=MO,TU", "BYMONTH=1,6;BYMONTHDAY=1;BYHOUR=9,10;BYMINUTE=0,15"
        )
        val own = freqs.flatMap { f -> listOf("FREQ=$f") + parts.map { "FREQ=$f;$it" } }
        val more = listOf(
            "FREQ=DAILY;COUNT=1", "FREQ=DAILY;COUNT=5", "FREQ=DAILY;COUNT=499", "FREQ=DAILY;INTERVAL=2;COUNT=10", "FREQ=DAILY;INTERVAL=10;COUNT=200", "FREQ=DAILY;UNTIL=20260301", "FREQ=DAILY;UNTIL=20260301T080000", "FREQ=DAILY;UNTIL=20260301T080000Z",
            "FREQ=DAILY;UNTIL=20260301T225959Z", "FREQ=DAILY;UNTIL=20200101", "FREQ=DAILY;UNTIL=19000101T000000Z", "FREQ=YEARLY;UNTIL=99991231T235959Z", "FREQ=YEARLY;UNTIL=99991231", "FREQ=DAILY;UNTIL=20260332", "FREQ=DAILY;UNTIL=never", "FREQ=DAILY;UNTIL=",
            "FREQ=DAILY;UNTIL=20260329T013000Z", "FREQ=DAILY;UNTIL=20261025T003000Z", "FREQ=DAILY;UNTIL=20261025T013000", "FREQ=WEEKLY;INTERVAL=2;BYDAY=TU,SU;WKST=MO;COUNT=8", "FREQ=WEEKLY;INTERVAL=2;BYDAY=TU,SU;WKST=SU;COUNT=8", "FREQ=WEEKLY;INTERVAL=2;BYDAY=MO,SU;WKST=SU",
            "FREQ=WEEKLY;WKST=SU;COUNT=6;BYDAY=TU,TH", "FREQ=WEEKLY;INTERVAL=3;WKST=SA", "FREQ=WEEKLY;INTERVAL=53;COUNT=10", "FREQ=MONTHLY;COUNT=20", "FREQ=MONTHLY;INTERVAL=2;BYDAY=1SU,-1SU;COUNT=10", "FREQ=MONTHLY;BYMONTHDAY=31;COUNT=12", "FREQ=MONTHLY;INTERVAL=18;BYMONTHDAY=10,11,12,13,14,15;COUNT=10",
            "FREQ=MONTHLY;BYDAY=FR;BYMONTHDAY=13;COUNT=8", "FREQ=MONTHLY;BYDAY=SA;BYMONTHDAY=7,8,9,10,11,12,13;COUNT=10", "FREQ=MONTHLY;BYDAY=TU,WE,TH;BYSETPOS=3;COUNT=3", "FREQ=MONTHLY;BYDAY=MO,TU,WE,TH,FR;BYSETPOS=-2;COUNT=7", "FREQ=MONTHLY;BYMONTHDAY=2,-1;COUNT=10",
            "FREQ=YEARLY;COUNT=10", "FREQ=YEARLY;INTERVAL=4;COUNT=10", "FREQ=YEARLY;INTERVAL=3;COUNT=10;BYYEARDAY=1,100,200", "FREQ=YEARLY;BYDAY=20MO;COUNT=3", "FREQ=YEARLY;BYDAY=TH;BYMONTH=6,7,8;COUNT=40", "FREQ=YEARLY;BYMONTH=2;BYMONTHDAY=29;COUNT=5", "FREQ=YEARLY;BYMONTH=2;BYMONTHDAY=30;COUNT=5",
            "FREQ=YEARLY;INTERVAL=4;BYMONTH=11;BYDAY=TU;BYMONTHDAY=2,3,4,5,6,7,8;COUNT=5", "FREQ=YEARLY;BYWEEKNO=53;COUNT=5", "FREQ=YEARLY;BYWEEKNO=1;BYDAY=MO;WKST=SU;COUNT=5", "FREQ=YEARLY;BYDAY=MO,TU,WE,TH,FR;BYMONTH=12;BYSETPOS=-1;COUNT=5", "FREQ=YEARLY;BYHOUR=6,18;BYSETPOS=-1;COUNT=5", "FREQ=YEARLY;BYDAY=-1SU;COUNT=4",
            "FREQ=HOURLY;INTERVAL=3;COUNT=12", "FREQ=HOURLY;INTERVAL=36;COUNT=30", "FREQ=HOURLY;BYHOUR=9,10,11;COUNT=9", "FREQ=HOURLY;UNTIL=20260106T170000Z", "FREQ=DAILY;BYHOUR=9,10,11,12,13,14,15,16;BYMINUTE=0,20,40;COUNT=40", "FREQ=DAILY;BYDAY=MO,TU,WE,TH,FR;COUNT=30", "FREQ=DAILY;BYMONTH=1;UNTIL=20280131T140000Z", "FREQ=DAILY;BYSETPOS=1",
            "FREQ=MINUTELY;INTERVAL=15;COUNT=6", "FREQ=SECONDLY;COUNT=3", "FREQ=FORTNIGHTLY", "FREQ=", "", "COUNT=5", "INTERVAL=2;FREQ=DAILY", "FREQ=DAILY;INTERVAL=0", "FREQ=DAILY;INTERVAL=-1", "FREQ=DAILY;INTERVAL=x", "FREQ=DAILY;INTERVAL=2147483648", "FREQ=DAILY;COUNT=0", "FREQ=DAILY;COUNT=-1", "FREQ=DAILY;COUNT=x", "FREQ=DAILY;COUNT=",
            "FREQ=DAILY;COUNT=5;UNTIL=20260110T000000Z", "freq=daily;count=3", "FREQ=Daily;COUNT=3", "FREQ=DAILY;COUNT=3;", ";FREQ=DAILY;COUNT=3", "FREQ=DAILY; COUNT=3", " FREQ=DAILY;COUNT=3 ", "FREQ=DAILY;;COUNT=3", "FREQ=DAILY;X-A=1;COUNT=3", "FREQ=DAILY;FOO=1;COUNT=3", "FREQ=DAILY;COUNT=3;COUNT=4", "FREQ=DAILY;FREQ=WEEKLY;COUNT=3", "FREQ:DAILY",
            "FREQ=WEEKLY;BYDAY=", "FREQ=WEEKLY;BYDAY=XX", "FREQ=WEEKLY;BYDAY=mo", "FREQ=WEEKLY;BYDAY=MO,,TU", "FREQ=WEEKLY;BYDAY=MO, TU", "FREQ=WEEKLY;BYDAY=0MO", "FREQ=WEEKLY;BYDAY=+1MO", "FREQ=MONTHLY;BYDAY=+2MO;COUNT=3", "FREQ=MONTHLY;BYDAY=6MO", "FREQ=YEARLY;BYDAY=54MO", "FREQ=WEEKLY;BYDAY=MO,MO;COUNT=4", "FREQ=WEEKLY;WKST=XX",
            "FREQ=MONTHLY;BYMONTHDAY=0", "FREQ=MONTHLY;BYMONTHDAY=32", "FREQ=MONTHLY;BYMONTHDAY=x", "FREQ=MONTHLY;BYMONTHDAY=-32", "FREQ=YEARLY;BYMONTH=13", "FREQ=YEARLY;BYMONTH=0", "FREQ=YEARLY;BYMONTH=5L", "FREQ=YEARLY;BYWEEKNO=0", "FREQ=YEARLY;BYWEEKNO=54", "FREQ=YEARLY;BYYEARDAY=0", "FREQ=YEARLY;BYYEARDAY=367", "FREQ=DAILY;BYHOUR=24",
            "FREQ=DAILY;BYHOUR=-1", "FREQ=DAILY;BYMINUTE=60", "FREQ=DAILY;BYSECOND=60;COUNT=3", "FREQ=DAILY;BYSECOND=61", "FREQ=MONTHLY;BYDAY=MO;BYSETPOS=0", "FREQ=MONTHLY;BYDAY=MO;BYSETPOS=367", "FREQ=MONTHLY;BYDAY=MO;BYSETPOS=6", "FREQ=YEARLY;RSCALE=GREGORIAN;SKIP=FORWARD;BYMONTH=2;BYMONTHDAY=30;COUNT=3", "RSCALE=GREGORIAN;FREQ=MONTHLY;SKIP=OMIT;BYMONTHDAY=31;COUNT=4",
            "RSCALE=GREGORIAN;FREQ=MONTHLY;SKIP=BACKWARD;BYMONTHDAY=31;COUNT=4", "RSCALE=CHINESE;FREQ=YEARLY;COUNT=3", "RSCALE=HEBREW;FREQ=YEARLY;BYMONTH=5L;SKIP=FORWARD;COUNT=3", "FREQ=YEARLY;WKST=MO;UNTIL=20300105T080000Z;INTERVAL=1;BYMONTH=1;BYMONTHDAY=5", "FREQ=WEEKLY;UNTIL=20261231T225959Z;BYDAY=MO;WKST=MO;INTERVAL=1",
            "FREQ=YEARLY;BYMONTH=1,2,3,4,5,6,7,8,9,10,11,12;BYMONTHDAY=1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20,21,22,23,24,25,26,27,28,29,30,31", "FREQ=MONTHLY;BYDAY=1MO,2TU,3WE,4TH,5FR,-1SA,-2SU;COUNT=20", "FREQ=YEARLY;BYDAY=1MO;BYMONTH=9;COUNT=3", "FREQ=YEARLY;BYYEARDAY=-366,60;COUNT=6", "FREQ=WEEKLY;BYDAY=MO;BYMONTH=1;COUNT=8"
        )
        (own + more).also { all -> check(all.toSet().size == all.size) { "a rule twice" } }
    }

    /** What a change of a rule looks like to the guests' answers (GuestStatuses): the old rule and the new one. */
    val changes: List<Pair<String, String>> = listOf(
        "FREQ=DAILY" to "FREQ=DAILY;UNTIL=20260201T080000Z", "FREQ=DAILY;COUNT=10" to "FREQ=DAILY;COUNT=5", "FREQ=DAILY;COUNT=5" to "FREQ=DAILY;COUNT=10", "FREQ=DAILY;COUNT=10" to "FREQ=DAILY;UNTIL=20260114", "FREQ=DAILY;COUNT=10" to "FREQ=DAILY;UNTIL=20260114T080000Z",
        "FREQ=WEEKLY;BYDAY=MO,WE,FR" to "FREQ=WEEKLY;BYDAY=MO,WE", "FREQ=WEEKLY;BYDAY=MO,WE;COUNT=20" to "FREQ=WEEKLY;BYDAY=MO;COUNT=10", "FREQ=WEEKLY" to "FREQ=WEEKLY;INTERVAL=2", "FREQ=WEEKLY;BYDAY=MO" to "FREQ=WEEKLY", "FREQ=WEEKLY;COUNT=4" to "FREQ=DAILY;INTERVAL=7;COUNT=4",
        "FREQ=MONTHLY" to "FREQ=MONTHLY;BYMONTHDAY=5", "FREQ=MONTHLY;BYDAY=1MO;COUNT=6" to "FREQ=MONTHLY;BYDAY=MO;BYSETPOS=1;COUNT=6", "FREQ=YEARLY;COUNT=5" to "FREQ=YEARLY;UNTIL=20280201", "FREQ=DAILY" to "FREQ=SECONDLY", "FREQ=DAILY;COUNT=3" to "nonsense",
        "FREQ=WEEKLY;BYDAY=MO,TU;WKST=SU;INTERVAL=2;COUNT=9" to "FREQ=WEEKLY;BYDAY=MO,TU;WKST=MO;INTERVAL=2;COUNT=9", "FREQ=HOURLY;COUNT=5" to "FREQ=HOURLY;COUNT=2", "FREQ=DAILY;UNTIL=20260329T070000Z" to "FREQ=DAILY;UNTIL=20260328T080000Z", "FREQ=DAILY" to "FREQ=DAILY;BYDAY=MO,TU,WE,TH,FR"
    )
}
