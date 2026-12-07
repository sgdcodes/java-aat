/*
  ============================================================
  TASKFLOW — the Java side of the to-do website
  ============================================================

  WHAT THIS FILE IS
  index.html is what the visitor sees: the layout, the colors, and
  the 3D animation. This file is what the website DOES.

  When someone adds a task, checks one off, deletes one, or taps the
  quote card, the browser sends that action here. This program updates
  the list, decides the schedule status, and sends the page back.

  HOW TO RUN IT (from this folder):
    java TaskFlow.java
  Then open http://127.0.0.1:8080

  HOW TO EXPLAIN IT:
    1. Show the running page.
    2. Point at the Task class — one object per to-do item.
    3. Point at tasks — the ArrayList that holds every item.
       That list is the only copy of the data.
    4. Point at addTask, editTask, toggleTask, and deleteTask —
       the four actions the buttons call.
    5. Point at statusOf — Scheduled, In progress, or Overdue.
    6. Point at buildPage — it fills the HTML with the current list.
    7. Point at InvalidTaskException and the try/catch in handle —
       empty names and bad times are caught instead of crashing.
    8. Point at ReminderWorker — a second thread that sends reminders
       while the website keeps running.
  ============================================================
*/

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;

public class TaskFlow {

    /* ---------- One task, and one quote ----------
       A class is a template. Each task the user adds is one Task object. */

    static class Task {
        long id;                 // unique number, so toggle/delete can find it
        String text;             // what the user typed
        boolean done;            // true once the circle is checked
        LocalDateTime startAt;   // scheduled start, or null if no time was set
        LocalDateTime endAt;     // scheduled end, or null

        Task(long id, String text, boolean done, LocalDateTime startAt, LocalDateTime endAt) {
            this.id = id;
            this.text = text;
            this.done = done;
            this.startAt = startAt;
            this.endAt = endAt;
        }
    }

    static class Quote {
        String text;
        String author;

        Quote(String text, String author) {
            this.text = text;
            this.author = author;
        }
    }

    /* ---------- Exception handling ----------
       A custom exception is our own error type. We THROW it when the
       user submits something we cannot accept. The catch block later
       shows the message and the program keeps running.

       extends Exception makes this a checked exception: Java forces
       addTask to declare "throws InvalidTaskException", and forces
       the caller to wrap the call in try/catch. */

    static class InvalidTaskException extends Exception {
        InvalidTaskException(String message) {
            super(message);   // the sentence we will show on the page
        }
    }

    /* The three labels a scheduled task can have. */
    enum Status {
        UNSCHEDULED,  // no start/end time
        SCHEDULED,    // the window is still in the future
        ACTIVE,       // the window is happening right now
        OVERDUE       // the window has passed and the task is still open
    }

    /* ---------- The data ----------
       tasks is the single source of truth. The page is rebuilt from
       this list every time someone does something. */

    static final List<Task> tasks = new ArrayList<Task>();
    static long nextId = 3;   // 1 and 2 are the two starter tasks below

    static final List<Quote> quotes = new ArrayList<Quote>();
    static int currentQuote = -1;   // index of the quote on screen; -1 means none yet
    static final Random random = new Random();

    /* Headlines. Java owns the list; the page only fades between them. */
    static final String[] taglines = {
        "Organize today. Achieve tomorrow.",
        "Plan better. Do more.",
        "Your tasks, simplified.",
        "Turn plans into progress.",
        "Stay organized. Stay productive.",
        "Manage every task with confidence.",
        "Where productivity begins.",
        "Every task. Every day.",
        "Make every minute count.",
        "Your productivity, your way."
    };

    static final DateTimeFormatter CLOCK_FORMAT =
            DateTimeFormatter.ofPattern("h:mm a", Locale.US);

    static final Object LOCK = new Object();   // website thread and reminder thread share this lock
    static final int PORT = 8080;

    /* Shown once after a bad Add or Save, then cleared. Empty means no error. */
    static String notice = "";

    /* The task whose text is currently in the form. -1 means the form is for a new task. */
    static long editingId = -1;

    /* Reminders the background thread has already sent. Newest stay on the page. */
    static final List<String> reminders = new ArrayList<String>();
    static final Set<String> reminded = new HashSet<String>();   // so the same reminder is not sent twice
    static final int REMINDER_WINDOW_MINUTES = 60;               // "starting soon" means within the next hour

    /* ---------- Clock, duration, and schedule rules ---------- */

    /** "4:15 PM" */
    static String formatTime(LocalDateTime date) {
        return date.format(CLOCK_FORMAT);
    }

    /** "45 min", "2h", or "1h 30m" */
    static String formatDuration(long totalMinutes) {
        long hours = totalMinutes / 60;
        long minutes = totalMinutes % 60;
        if (hours == 0) {
            return minutes + " min";
        }
        if (minutes == 0) {
            return hours + "h";
        }
        return hours + "h " + minutes + "m";
    }

    /**
     * Turns the "10:00" from the time box into a real date.
     * A blank box is allowed — it means "no time set" — so we return null.
     * Anything that is not a real time is invalid: LocalTime.parse throws
     * DateTimeParseException, and we catch it here so it becomes our own
     * InvalidTaskException instead of crashing the server.
     * If that time already happened today, it means tomorrow.
     */
    static LocalDateTime timeStringToDate(String timeStr) throws InvalidTaskException {
        if (timeStr == null || timeStr.isBlank()) {
            return null;
        }
        try {
            LocalTime time = LocalTime.parse(timeStr);
            LocalDateTime date = LocalDateTime.of(LocalDate.now(), time);
            if (date.isBefore(LocalDateTime.now())) {
                date = date.plusDays(1);
            }
            return date;
        } catch (DateTimeParseException ex) {
            throw new InvalidTaskException(
                    "Invalid time \"" + timeStr + "\". Use a time like 10:30.");
        }
    }

    /** Compare a task's window with the current time. */
    static Status statusOf(Task task, LocalDateTime now) {
        if (task.startAt == null || task.endAt == null) {
            return Status.UNSCHEDULED;
        }
        if (!task.done && now.isAfter(task.endAt)) {
            return Status.OVERDUE;
        }
        if (!task.done && !now.isBefore(task.startAt) && !now.isAfter(task.endAt)) {
            return Status.ACTIVE;
        }
        return Status.SCHEDULED;
    }

    static final DateTimeFormatter INPUT_TIME = DateTimeFormatter.ofPattern("HH:mm");

    /* ---------- The four actions ---------- */

    /** Find one task by its id. Returns null when that id is not in the list. */
    static Task findTask(long id) {
        for (int i = 0; i < tasks.size(); i++) {
            if (tasks.get(i).id == id) {
                return tasks.get(i);
            }
        }
        return null;
    }

    /**
     * Checks the name and the two time boxes.
     * Used by both Add and Edit, so both follow the same rules.
     * The task is only changed after every check has passed.
     */
    static void applyEdits(Task task, String text, String startText, String endText) throws InvalidTaskException {
        String value = text == null ? "" : text.trim();
        if (value.isEmpty()) {
            // throw jumps to the catch in handle(). The task is left unchanged.
            throw new InvalidTaskException(
                    "Task name cannot be empty. Type what you need to do, then press the button.");
        }

        LocalDateTime startAt = timeStringToDate(startText);
        LocalDateTime endAt = timeStringToDate(endText);

        // One box filled and the other left blank is not a real schedule.
        if ((startAt == null) != (endAt == null)) {
            throw new InvalidTaskException(
                    "Enter both a start time and an end time, or leave both blank.");
        }

        if (startAt != null && endAt != null && !endAt.isAfter(startAt)) {
            // 11 PM – 12 AM: end landed before the start, so push it one day.
            endAt = endAt.plusDays(1);
        }

        task.text = value;
        task.startAt = startAt;
        task.endAt = endAt;
    }

    /**
     * Checks the form, then adds the task.
     * throws InvalidTaskException means: this method does not handle the
     * error itself. It reports the problem and lets handle() catch it.
     */
    static void addTask(String text, String startText, String endText) throws InvalidTaskException {
        Task task = new Task(nextId, "", false, null, null);
        applyEdits(task, text, startText, endText);
        tasks.add(task);
        nextId = nextId + 1;
    }

    /**
     * Changes the name and times of a task that is already in the list.
     * The id and the done/not-done mark stay as they were.
     */
    static void editTask(long id, String text, String startText, String endText) throws InvalidTaskException {
        Task task = findTask(id);
        if (task == null) {
            throw new InvalidTaskException("That task is no longer on the list.");
        }
        applyEdits(task, text, startText, endText);
        // The time may have changed, so this task can be reminded again.
        reminded.removeIf(key -> key.startsWith(id + ":"));
    }

    static void toggleTask(long id) {
        for (int i = 0; i < tasks.size(); i++) {
            Task task = tasks.get(i);
            if (task.id == id) {
                task.done = !task.done;
                return;
            }
        }
    }

    static void deleteTask(long id) {
        for (int i = 0; i < tasks.size(); i++) {
            if (tasks.get(i).id == id) {
                tasks.remove(i);
                return;
            }
        }
    }

    /** Pick a random quote, never the one already on screen. */
    static void pickNewQuote() {
        if (quotes.isEmpty()) {
            return;
        }
        int i = random.nextInt(quotes.size());
        if (quotes.size() > 1) {
            while (i == currentQuote) {
                i = random.nextInt(quotes.size());
            }
        }
        currentQuote = i;
    }

    /* ---------- Progress ---------- */

    static int doneCount() {
        int count = 0;
        for (int i = 0; i < tasks.size(); i++) {
            if (tasks.get(i).done) {
                count = count + 1;
            }
        }
        return count;
    }

    static String statsText() {
        if (tasks.isEmpty()) {
            return "No tasks yet";
        }
        return doneCount() + " of " + tasks.size() + " done";
    }

    /** 0 when nothing is done, 100 when every task is done. */
    static int progressPercent() {
        if (tasks.isEmpty()) {
            return 0;
        }
        return (int) Math.round(100.0 * doneCount() / tasks.size());
    }

    /** Same progress, as 0.0–1.0, for the 3D orb. */
    static String progressFraction() {
        if (tasks.isEmpty()) {
            return "0";
        }
        return String.valueOf((double) doneCount() / tasks.size());
    }

    /* ---------- Turn the list into HTML ----------
       The browser does not keep its own copy of the tasks.
       These methods write the list into the page. */

    static String esc(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    static String renderMeta(Task task) {
        if (task.startAt == null || task.endAt == null) {
            return "";
        }
        Status status = statusOf(task, LocalDateTime.now());
        long minutes = Duration.between(task.startAt, task.endAt).toMinutes();
        String start = formatTime(task.startAt);
        String end = formatTime(task.endAt);

        String css = "task-meta";
        String sentence = "Duration " + formatDuration(minutes)
                + " · <span class=\"deadline\">Done by " + end + "</span>";
        if (status == Status.OVERDUE) {
            css = "task-meta overdue";
            sentence = "Was scheduled " + start + "–" + end
                    + " · <span class=\"deadline\">Overdue — due by " + end + "</span>";
        } else if (status == Status.ACTIVE) {
            css = "task-meta active";
            sentence = "In progress now · <span class=\"deadline\">Done by " + end + "</span>";
        }
        return "<div class=\"" + css + "\">⏱ " + sentence + "</div>";
    }

    static String renderTasks() {
        StringBuilder html = new StringBuilder();
        for (int i = 0; i < tasks.size(); i++) {
            Task task = tasks.get(i);
            String color = "c" + (task.id % 5);          // five ring colors, repeating
            String done = task.done ? " done" : "";

            html.append(task.id == editingId ? "<li class=\"editing\">" : "<li>");
            html.append("<form method=\"post\" action=\"/toggle\">");
            html.append("<input type=\"hidden\" name=\"id\" value=\"").append(task.id).append("\">");
            html.append("<button type=\"submit\" class=\"ring ")
                    .append(color).append(done)
                    .append("\" aria-label=\"Toggle task\"></button>");
            html.append("</form>");

            html.append("<div class=\"task-main\">");
            html.append("<span class=\"task-text").append(done).append("\">")
                    .append(esc(task.text)).append("</span>");
            html.append(renderMeta(task));
            html.append("</div>");

            html.append("<a class=\"edit\" href=\"/edit?id=").append(task.id).append("\">Edit</a>");

            html.append("<form method=\"post\" action=\"/delete\">");
            html.append("<input type=\"hidden\" name=\"id\" value=\"").append(task.id).append("\">");
            html.append("<button type=\"submit\" class=\"delete\" aria-label=\"Delete task\">&times;</button>");
            html.append("</form>");
            html.append("</li>");
        }
        return html.toString();
    }

    static String taglinesJson() {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < taglines.length; i++) {
            if (i > 0) {
                json.append(',');
            }
            json.append('"').append(esc(taglines[i])).append('"');
        }
        json.append(']');
        return json.toString();
    }

    /**
     * Read index.html and drop the live data into the marked spots
     * (__TASK_LIST__, __STATS__, and the rest). HTML and CSS stay in
     * that file; only the changing parts are filled in here.
     */
    static String buildPage() throws IOException {
        String html = Files.readString(Path.of("index.html"));
        Quote quote = quotes.get(currentQuote);

        // Take the error message, then clear it, so a refresh does not show it again.
        String shownNotice = notice;
        notice = "";

        html = html.replace("__TAGLINE__", esc(taglines[0]));
        html = html.replace("__TAGLINES_JSON__", taglinesJson());
        html = html.replace("__QUOTE_TEXT__", esc(quote.text));
        html = html.replace("__QUOTE_AUTHOR__", esc(quote.author));
        html = html.replace("__STATS__", esc(statsText()));
        html = html.replace("__BAR_WIDTH__", progressPercent() + "%");
        html = html.replace("__ORB_PROGRESS__", progressFraction());
        html = html.replace("__EMPTY_DISPLAY__", tasks.isEmpty() ? "block" : "none");
        html = html.replace("__NOTICE__", esc(shownNotice));
        html = html.replace("__NOTICE_DISPLAY__", shownNotice.isEmpty() ? "none" : "block");
        html = html.replace("__REMINDERS__", renderReminders());
        html = html.replace("__TASK_LIST__", renderTasks());

        Task editing = findTask(editingId);
        if (editing == null) {
            editingId = -1;
            html = html.replace("__FORM_ACTION__", "/add");
            html = html.replace("__FORM_ID__", "");
            html = html.replace("__FORM_TEXT__", "");
            html = html.replace("__FORM_START__", "");
            html = html.replace("__FORM_END__", "");
            html = html.replace("__FORM_BUTTON__", "Add");
            html = html.replace("__FORM_HEADING__", "");
            html = html.replace("__FORM_HEADING_DISPLAY__", "none");
            html = html.replace("__FORM_CANCEL__", "");
        } else {
            String startValue = editing.startAt == null ? "" : editing.startAt.format(INPUT_TIME);
            String endValue = editing.endAt == null ? "" : editing.endAt.format(INPUT_TIME);
            html = html.replace("__FORM_ACTION__", "/update");
            html = html.replace("__FORM_ID__",
                    "<input type=\"hidden\" name=\"id\" value=\"" + editing.id + "\">");
            html = html.replace("__FORM_TEXT__", esc(editing.text));
            html = html.replace("__FORM_START__", startValue);
            html = html.replace("__FORM_END__", endValue);
            html = html.replace("__FORM_BUTTON__", "Save");
            html = html.replace("__FORM_HEADING__", "Editing “" + esc(editing.text) + "”");
            html = html.replace("__FORM_HEADING_DISPLAY__", "block");
            html = html.replace("__FORM_CANCEL__",
                    "<a class=\"cancel-edit\" href=\"/edit?id=0\">Cancel</a>");
        }
        return html;
    }

    /* ---------- Multithreading: the reminder thread ----------
       The website already runs on one thread (the server).
       A second thread walks the task list on its own and sends
       reminders, without waiting for anyone to click.

       Runnable is the job. Thread is the worker that runs that job.
       We call start(), not run(). start() creates a real second thread.
       run() would do the work on the thread we are already on.

       synchronized (LOCK) is required because this thread and the
       website thread both read and write the same task list.
       Only one of them may touch it at a time. */

    static class ReminderWorker implements Runnable {
        @Override
        public void run() {
            // Thread.currentThread() is THIS background thread, not main.
            System.out.println("[Reminder thread] Started. Name: "
                    + Thread.currentThread().getName());

            while (!Thread.currentThread().isInterrupted()) {
                try {
                    sendDueReminders();
                    Thread.sleep(5000);   // pause 5 seconds, then check again
                } catch (InterruptedException ex) {
                    // sleep() throws this if someone asks the thread to stop.
                    // We catch it so the thread ends cleanly instead of crashing.
                    Thread.currentThread().interrupt();
                    System.out.println("[Reminder thread] Stopped.");
                    break;
                }
            }
        }
    }

    /** Look at every open task and send a reminder if it is due. */
    static void sendDueReminders() {
        synchronized (LOCK) {
            LocalDateTime now = LocalDateTime.now();
            for (int i = 0; i < tasks.size(); i++) {
                Task task = tasks.get(i);
                if (task.done || task.startAt == null) {
                    continue;   // finished tasks, and tasks with no time, are skipped
                }

                Status status = statusOf(task, now);
                String kind = null;
                String message = null;

                if (status == Status.OVERDUE) {
                    kind = "overdue";
                    message = "Overdue: \"" + task.text + "\" was due by "
                            + formatTime(task.endAt) + ".";
                } else if (status == Status.ACTIVE) {
                    kind = "now";
                    message = "In progress: \"" + task.text + "\" — finish by "
                            + formatTime(task.endAt) + ".";
                } else if (status == Status.SCHEDULED) {
                    long minutesUntil = Duration.between(now, task.startAt).toMinutes();
                    if (minutesUntil <= REMINDER_WINDOW_MINUTES) {
                        kind = "soon";
                        message = "Starting soon: \"" + task.text + "\" begins at "
                                + formatTime(task.startAt) + ".";
                    }
                }

                if (kind == null) {
                    continue;
                }

                // id + kind: task 4 can be reminded once for "soon" and later once for "now".
                String key = task.id + ":" + kind;
                if (reminded.contains(key)) {
                    continue;
                }
                reminded.add(key);
                reminders.add(message);
                if (reminders.size() > 6) {
                    reminders.remove(0);   // keep only the latest few on the page
                }
                System.out.println("[Reminder thread] " + message);
            }
        }
    }

    /** The HTML block the page shows. Empty when nothing has been sent yet. */
    static String renderReminders() {
        if (reminders.isEmpty()) {
            return "";
        }
        StringBuilder html = new StringBuilder();
        html.append("<div class=\"reminders\">");
        html.append("<div class=\"reminders-title\">Reminders</div>");
        html.append("<ul>");
        for (int i = reminders.size() - 1; i >= 0; i--) {
            html.append("<li>").append(esc(reminders.get(i))).append("</li>");
        }
        html.append("</ul></div>");
        return html.toString();
    }

    /* ---------- The web server ----------
       A request comes in. We update the list if needed, then send
       the page back. After a button press the browser is sent to /
       again, so a refresh does not repeat the same action. */

    static Map<String, String> readForm(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        String text = new String(body, StandardCharsets.UTF_8);
        Map<String, String> fields = new LinkedHashMap<String, String>();
        if (text.isBlank()) {
            return fields;
        }
        String[] pairs = text.split("&");
        for (int i = 0; i < pairs.length; i++) {
            String[] pieces = pairs[i].split("=", 2);
            String key = URLDecoder.decode(pieces[0], StandardCharsets.UTF_8);
            String value = pieces.length > 1
                    ? URLDecoder.decode(pieces[1], StandardCharsets.UTF_8)
                    : "";
            fields.put(key, value);
        }
        return fields;
    }

    static long idFromQuery(HttpExchange exchange) {
        String query = exchange.getRequestURI().getQuery();
        if (query == null || query.isBlank()) {
            return -1;
        }
        String[] pairs = query.split("&");
        for (int i = 0; i < pairs.length; i++) {
            String[] pieces = pairs[i].split("=", 2);
            if (pieces[0].equals("id") && pieces.length > 1) {
                try {
                    return Long.parseLong(pieces[1].trim());
                } catch (NumberFormatException ex) {
                    return -1;
                }
            }
        }
        return -1;
    }

    static long readId(Map<String, String> fields) {
        String raw = fields.get("id");
        if (raw == null || raw.isBlank()) {
            return -1;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    static void redirectHome(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Location", "/");
        exchange.sendResponseHeaders(303, -1);
        exchange.close();
    }

    static void sendPage(HttpExchange exchange) throws IOException {
        byte[] bytes = buildPage().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(200, bytes.length);
        OutputStream out = exchange.getResponseBody();
        out.write(bytes);
        out.close();
    }

    static void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();

        synchronized (LOCK) {
            if (method.equals("POST") && path.equals("/add")) {
                Map<String, String> fields = readForm(exchange);
                try {
                    addTask(fields.get("text"), fields.get("start"), fields.get("end"));
                    notice = "";   // the add worked, so clear any old error
                } catch (InvalidTaskException ex) {
                    // The bad input was refused. getMessage() is the sentence
                    // we wrote in the throw. The server does not crash.
                    notice = ex.getMessage();
                    System.out.println("[Exception handled] " + ex.getMessage());
                }
                redirectHome(exchange);
                return;
            }
            if (method.equals("POST") && path.equals("/update")) {
                Map<String, String> fields = readForm(exchange);
                long id = readId(fields);
                try {
                    editTask(id, fields.get("text"), fields.get("start"), fields.get("end"));
                    editingId = -1;   // back to the normal Add form
                    notice = "";
                } catch (InvalidTaskException ex) {
                    editingId = id;   // keep the form open on the same task
                    notice = ex.getMessage();
                    System.out.println("[Exception handled] " + ex.getMessage());
                }
                redirectHome(exchange);
                return;
            }
            if (method.equals("GET") && path.equals("/edit")) {
                long id = idFromQuery(exchange);
                if (findTask(id) == null) {
                    editingId = -1;   // Cancel, or an id that is not on the list
                } else {
                    editingId = id;
                }
                redirectHome(exchange);
                return;
            }
            if (method.equals("POST") && path.equals("/toggle")) {
                toggleTask(readId(readForm(exchange)));
                redirectHome(exchange);
                return;
            }
            if (method.equals("POST") && path.equals("/delete")) {
                deleteTask(readId(readForm(exchange)));
                redirectHome(exchange);
                return;
            }
            if (method.equals("GET") && path.equals("/quote")) {
                pickNewQuote();
                redirectHome(exchange);
                return;
            }
            if (method.equals("GET") && path.equals("/reminders")) {
                // The page asks for this every few seconds so a reminder
                // sent by the other thread shows up without a full reload.
                byte[] bytes = renderReminders().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
                return;
            }
            if (method.equals("GET") && (path.equals("/") || path.equals("/index.html"))) {
                sendPage(exchange);
                return;
            }
        }

        byte[] message = "Not found".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(404, message.length);
        exchange.getResponseBody().write(message);
        exchange.close();
    }

    static void loadStarterData() {
        tasks.add(new Task(1, "Move your mouse over the quote card", false, null, null));
        tasks.add(new Task(2, "Add your first real task below", false, null, null));

        quotes.add(new Quote("The secret of getting ahead is getting started.", "Mark Twain"));
        quotes.add(new Quote("Small daily improvements are the key to staggering long-term results.", "James Clear"));
        quotes.add(new Quote("Do the hard jobs first. The easy jobs will take care of themselves.", "Dale Carnegie"));
        quotes.add(new Quote("Action is the foundational key to all success.", "Pablo Picasso"));
        quotes.add(new Quote("You don't have to see the whole staircase, just take the first step.", "Martin Luther King Jr."));
        quotes.add(new Quote("A year from now you may wish you had started today.", "Karen Lamb"));
        quotes.add(new Quote("Focus on being productive instead of busy.", "Tim Ferriss"));
        quotes.add(new Quote("Well begun is half done.", "Aristotle"));
        quotes.add(new Quote("What you do today can improve all your tomorrows.", "Ralph Marston"));
        quotes.add(new Quote("One task at a time is the quiet art of finishing things.", "TaskFlow"));
        pickNewQuote();
    }

    public static void main(String[] args) throws IOException {
        loadStarterData();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", PORT), 0);
        server.createContext("/", TaskFlow::handle);
        server.start();

        // Second thread. Daemon means it stops when the program stops,
        // instead of keeping Java alive by itself.
        Thread reminderThread = new Thread(new ReminderWorker(), "reminder-thread");
        reminderThread.setDaemon(true);
        reminderThread.start();

        System.out.println("TaskFlow is running.");
        System.out.println("Open http://127.0.0.1:" + PORT);
        System.out.println("Logic is in TaskFlow.java. Layout and colors are in index.html.");
    }
}
