import java.io.*;
import java.net.*;

public class ChatClient {

    // ANSI colour codes for a lively terminal experience
    static final String RESET  = "\u001B[0m";
    static final String CYAN   = "\u001B[36m";
    static final String GREEN  = "\u001B[32m";
    static final String YELLOW = "\u001B[33m";
    static final String RED    = "\u001B[31m";
    static final String BOLD   = "\u001B[1m";

    public static void main(String[] args) {
        String host = (args.length > 0) ? args[0] : "localhost";
        int    port = (args.length > 1) ? Integer.parseInt(args[1]) : 1234;

        System.out.println(BOLD + CYAN
                + "=== ChatApp Client — connecting to " + host + ":" + port + " ==="
                + RESET);

        // try-with-resources fixes the 'socket is never closed' warning
        try (Socket socket = new Socket(host, port);
             BufferedReader in = new BufferedReader(
                     new InputStreamReader(socket.getInputStream()));
             PrintWriter out = new PrintWriter(socket.getOutputStream(), true);
             BufferedReader userInput = new BufferedReader(
                     new InputStreamReader(System.in))) {

            // Background thread: continuously print messages arriving from server
            Thread readerThread = new Thread(() -> {
                try {
                    String msg;
                    while ((msg = in.readLine()) != null) {
                        printFormatted(msg);
                    }
                } catch (IOException e) {
                    System.out.println(RED + "Disconnected from server." + RESET);
                }
            });
            readerThread.setDaemon(true); // dies when main thread exits
            readerThread.start();

            // Main thread: read user keyboard input and send to server
            String input;
            while ((input = userInput.readLine()) != null) {
                out.println(input);
                if (input.trim().equalsIgnoreCase("/quit")) {
                    // Give server a moment to echo goodbye, then exit
                    Thread.sleep(300);
                    break;
                }
            }

        } catch (ConnectException e) {
            System.out.println(RED + "Could not connect to server at "
                    + host + ":" + port + ". Is ChatServer running?" + RESET);
        } catch (IOException | InterruptedException e) {
            System.err.println("Client error: " + e.getMessage());
        }

        System.out.println(CYAN + "=== Session ended. Bye! ===" + RESET);
    }

    /** Apply colour based on message type. */
    static void printFormatted(String msg) {
        if (msg.startsWith("SERVER:")) {
            System.out.println(YELLOW + msg + RESET);
        } else if (msg.startsWith("***")) {
            // Join / leave announcements
            System.out.println(GREEN + msg + RESET);
        } else if (msg.startsWith("[PM")) {
            // Private messages
            System.out.println(BOLD + CYAN + msg + RESET);
        } else {
            System.out.println(msg);
        }
    }
}