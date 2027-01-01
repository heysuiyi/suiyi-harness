package online.putl.example.coding;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;

/** The model sees neither the approval prompt nor its answer. */
record Terminal(BufferedReader input, PrintWriter out, PrintWriter err, boolean interactive) {
    String ask(String prompt) throws IOException {
        err.print(prompt);
        err.flush();
        return input.readLine();
    }

    void log(String text) {
        err.println(safe(text));
    }

    void stream(String text) {
        out.print(safe(text));
        out.flush();
    }

    static String safe(String text) {
        return text.replaceAll("[\\p{Cc}\\p{Cf}&&[^\\n\\t]]", "�");
    }
}
