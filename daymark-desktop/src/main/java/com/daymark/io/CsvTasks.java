package com.daymark.io;

import com.daymark.domain.Task;

import java.util.List;

/** Writes task lists as CSV for spreadsheets. */
public class CsvTasks {

    private static final String HEADER = "title,description,due_date,priority,repeats,done,created_at";

    public static String toCsv(List<Task> tasks) {
        StringBuilder sb = new StringBuilder();
        sb.append(HEADER).append("\r\n");
        for (Task task : tasks) {
            sb.append(escape(task.title())).append(',');
            sb.append(escape(task.description())).append(',');
            sb.append(task.dueDate() == null ? "" : task.dueDate().toString()).append(',');
            sb.append(task.priority().name()).append(',');
            sb.append(task.recurrence().name()).append(',');
            sb.append(task.done()).append(',');
            sb.append(task.createdAt().toString());
            sb.append("\r\n");
        }
        return sb.toString();
    }

    // wrap in quotes if the text has a comma, quote or line break in it (quotes get doubled)
    private static String escape(String text) {
        if (text == null) {
            return "";
        }
        if (text.contains(",") || text.contains("\"") || text.contains("\n") || text.contains("\r")) {
            return "\"" + text.replace("\"", "\"\"") + "\"";
        }
        return text;
    }
}
