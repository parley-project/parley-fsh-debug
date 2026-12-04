/**
 *	Copyright 2026 Tony Bringardner
 *
 *	Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with the License. 
 *	You may obtain a copy of the License at
 *
 *	http://www.apache.org/licenses/LICENSE-2.0
 *
 *	Unless required by applicable law or agreed to in writing, software distributed under the License is distributed 
 *	on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for 
 *	the specific language governing permissions and limitations under the License.
 */
package us.bringardner.fsh.debug;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import us.bringardner.fsh.Console;
import us.bringardner.fsh.ConsoleSignal;
import us.bringardner.fsh.DebugContext.RunState;
import us.bringardner.fsh.FshList;
import us.bringardner.fsh.ShellContext;
import us.bringardner.fsh.Argument;
import us.bringardner.fsh.job.AbstractJob;
import us.bringardner.fsh.job.ForgroundJob;
import us.bringardner.fsh.syntax.Parser;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;

/**
 * One run of a script with fsh, on its own thread: its arguments, its standard streams
 * (the UI's console, or redirect files, which are closed when the run ends) and, for
 * debugging, a DebugSession.
 */
public class ScriptRun {

	private static final AtomicInteger count = new AtomicInteger();

	static {
		// Scripts run inside the IDE: a script's exit (or a cancelled run) ends the script,
		// not the JVM. fsh's default, for its own command line, is to exit the JVM.
		Console.exitJvm = false;
	}

	public interface Listener {
		/**
		 * The run ended. Called on the run's thread.
		 * @param ctx the script's context (for its variables), or null if it didn't start
		 * @param error why it couldn't start (a redirect file couldn't be opened, say), or null
		 */
		void finished(ScriptRun run, int exitCode, ShellContext ctx, Exception error);
	}

	private final String code;
	private final Listener listener;
	private String scriptName = "fsh";
	private String arguments = "";
	private String stdInFile = "";
	private String stdOutFile = "";
	private String stdErrFile = "";
	private String workingDirectory = "";
	private Map<String,String> environment = new LinkedHashMap<>();
	private InputStream in = System.in;
	private PrintStream out = System.out;
	private PrintStream err = System.err;
	private DebugSession debug;
	// -Xss4m
	private long stackSize = 1024*1024;

	private final List<Closeable> opened = new ArrayList<>();
	private volatile boolean canceled;
	private volatile AbstractJob job;
	private Thread thread;

	/** @param code the script, as in the editor (it runs as it is, so $LINENO is the editor's line) */
	public ScriptRun(String code, Listener listener) {
		this.code = code;
		this.listener = listener;
	}

	/** $0 */
	public ScriptRun scriptName(String name) {
		scriptName = name;
		return this;
	}

	/** Arguments separated by white space. */
	public ScriptRun arguments(String arguments) {
		this.arguments = arguments;
		return this;
	}

	/** The run's standard streams, used where there's no redirect file. */
	public ScriptRun console(InputStream in, PrintStream out, PrintStream err) {
		this.in = in;
		this.out = out;
		this.err = err;
		return this;
	}

	/** Files (paths any file system understands) to redirect to; "" or null for the console. */
	public ScriptRun redirects(String stdIn, String stdOut, String stdErr) {
		stdInFile = stdIn == null ? "" : stdIn.trim();
		stdOutFile = stdOut == null ? "" : stdOut.trim();
		stdErrFile = stdErr == null ? "" : stdErr.trim();
		return this;
	}

	/**
	 * The directory the script starts in: a path any file system understands, which must be a
	 * directory (the run ends with an error if it isn't). "" or null for the directory a new shell
	 * starts in, as before.
	 */
	public ScriptRun workingDirectory(String directory) {
		workingDirectory = directory == null ? "" : directory.trim();
		return this;
	}

	/**
	 * Environment variables the script has besides the shell's own environment (ShellEnvironment's):
	 * a variable with the same name as one of those has this value instead. They are set before
	 * the startup file FSH_ENV names runs.
	 * @param variables name to value, or null for none
	 * @throws IllegalArgumentException a name is empty or has an '=' in it, or a value is null
	 */
	public ScriptRun environment(Map<String,String> variables) {
		Map<String,String> copy = new LinkedHashMap<>();
		if( variables != null ) {
			for(Map.Entry<String,String> e : variables.entrySet()) {
				String name = e.getKey();
				if( name == null || name.isEmpty() || name.indexOf('=') >= 0 ) {
					throw new IllegalArgumentException("Not a name of an environment variable: '"+name+"'");
				}
				if( e.getValue() == null ) {
					throw new IllegalArgumentException("The environment variable "+name+" has no value");
				}
				copy.put(name, e.getValue());
			}
		}
		environment = copy;
		return this;
	}

	/** Lets the run be stopped (and, if the session is active, debugged). */
	public ScriptRun debug(DebugSession debug) {
		this.debug = debug;
		return this;
	}

	public ScriptRun stackSize(long bytes) {
		stackSize = bytes;
		return this;
	}

	public synchronized void start() {
		if( thread != null ) {
			throw new IllegalStateException("Already started");
		}
		thread = new Thread(null, this::run, "Execute thread "+count.incrementAndGet(), stackSize);
		thread.setDaemon(true);
		thread.start();
	}

	/** True until the script has ended. */
	public boolean isRunning() {
		AbstractJob j = job;
		return j != null ? j.isAlive() : thread != null && thread.isAlive();
	}

	public boolean isCanceled() {
		return canceled;
	}

	/** Stops the script: kills it, and stops it at its next statement if it's in a loop. */
	public synchronized void cancel() {
		canceled = true;
		AbstractJob j = job;
		if( j != null ) {
			j.handleSignal(ConsoleSignal.Kill);
			// the script runs on the job's thread: wake it if it's waiting for input
			j.interuptJob();
		}
		if( debug != null ) {
			debug.setCurrentState(RunState.Terminate);
		}
		interrupt();
	}

	/** Interrupts the run's thread, for a script blocked on input. */
	public synchronized void interrupt() {
		if( thread != null ) {
			thread.interrupt();
		}
	}

	/**
	 * Waits up to millis (0 for ever) for the run to end.
	 * @return true if it has ended
	 */
	public boolean join(long millis) throws InterruptedException {
		Thread t;
		synchronized (this) {
			t = thread;
		}
		if( t != null ) {
			t.join(millis);
			return !t.isAlive();
		}
		return true;
	}

	private void run() {
		int exitCode = 0;
		ShellContext sc = null;
		Exception error = null;
		try {
			if( !code.isBlank()) {
				Console console = createConsole();
				// the startup file a script has, as fsh script: FSH_ENV's (before the debugger is
				// on: it doesn't stop in it)
				try {
					console.runStartupFiles(us.bringardner.fsh.Invocation.parse());
				} catch (us.bringardner.fsh.Invocation.Bad e) {
					// (no words: nothing to be wrong)
				}
				if( debug != null ) {
					debug.setCurrentState(RunState.Running);
					console.setDebugContext(debug);
				}
				sc = new ShellContext(console);

				// (with cancel's lock: a cancel before this sees no job, and the job doesn't start)
				synchronized (this) {
					if( !canceled ) {
						job = new ForgroundJob(sc, code);
						job.start();
					}
				}
				if( job == null ) {
					// stopped while the shell was being set up: as a killed run ends
					exitCode = 128+9;
				} else {
					while(job.isAlive()) {
						try {
							job.join(0);
						} catch (InterruptedException e) {
							// cancel() interrupts; the kill signal it sent ends the job
						}
					}
					exitCode = job.getExitCode();
				}
			}
		} catch (Exception e) {
			error = e;
			exitCode = 1;
		} finally {
			error = closeRedirects(error);
		}
		listener.finished(this, exitCode, sc, error);
	}

	/**
	 * What every run's shell is given before its script starts: the environment a terminal
	 * would give it (see ShellEnvironment), $0 and the arguments.
	 */
	private static void setUp(Console console, String scriptName, String arguments) {
		for(Map.Entry<String,String> e : ShellEnvironment.forScripts().entrySet()) {
			console.setEnvironmentVariable(e.getKey(), e.getValue());
		}
		FshList args = new FshList();
		args.add(new Argument(scriptName));
		for (String a : ScriptText.splitArguments(arguments)) {
			args.add( new Argument(a));
		}
		console.setPositionalParameters(true, args);
	}

	/**
	 * The variables the next run would start with, for a debugger's view while nothing runs: the
	 * shell's own, the environment's (ShellEnvironment's included), $0 and the arguments as $1,
	 * $2 ... A new shell is set up as a run's is, and asked. What the startup file FSH_ENV names
	 * would set isn't there: that file runs when the script does, not for this.
	 * <p>
	 * It waits for ShellEnvironment's variables if they're still being got (see
	 * ShellEnvironment.whenKnown). Call it while no script is starting: fsh's parser asks the
	 * newest shell for its aliases, and that is put back as it was only if nothing else changed
	 * it meanwhile.
	 *
	 * @param scriptName $0
	 * @param arguments separated by white space
	 */
	public static Map<String,Object> startVariables(String scriptName, String arguments) {
		// (a new Console makes itself the one fsh's parser asks: see Console's constructor)
		java.util.function.Function<String,String> aliases = Parser.aliases;
		java.util.function.BooleanSupplier posixMode = Parser.posixMode;
		Console console = new Console();
		java.util.function.Function<String,String> ownAliases = Parser.aliases;
		java.util.function.BooleanSupplier ownPosixMode = Parser.posixMode;
		try {
			setUp(console, scriptName, arguments);
			return new ShellContext(console).getVariables();
		} finally {
			if( Parser.aliases == ownAliases ) {
				Parser.aliases = aliases;
			}
			if( Parser.posixMode == ownPosixMode ) {
				Parser.posixMode = posixMode;
			}
		}
	}

	private Console createConsole() throws IOException {
		Console console = new Console();
		setUp(console, scriptName, arguments);
		for(Map.Entry<String,String> e : environment.entrySet()) {
			console.setEnvironmentVariable(e.getKey(), e.getValue());
		}
		if(!workingDirectory.isEmpty()) {
			FileSource dir = FileSourceFactory.getDefaultFactory().createFileSource(workingDirectory);
			if( !dir.isDirectory() ) {
				throw new IOException("The working directory is not a directory: "+workingDirectory);
			}
			console.setCurrentDirectory(dir);
		}
		console.setStdIn(in);
		console.setStdOut(out);
		console.setStdErr(err);

		if(!stdInFile.isEmpty()) {
			FileSource file = FileSourceFactory.getDefaultFactory().createFileSource(stdInFile);
			InputStream fin = file.getInputStream();
			opened.add(fin);
			console.setStdIn(fin);
		}
		if(!stdOutFile.isEmpty()) {
			FileSource file = FileSourceFactory.getDefaultFactory().createFileSource(stdOutFile);
			PrintStream fout = new PrintStream(file.getOutputStream(), true, StandardCharsets.UTF_8);
			opened.add(fout);
			console.setStdOut(fout);
		}
		if(!stdErrFile.isEmpty()) {
			FileSource file = FileSourceFactory.getDefaultFactory().createFileSource(stdErrFile);
			PrintStream ferr = new PrintStream(file.getOutputStream(), true, StandardCharsets.UTF_8);
			opened.add(ferr);
			console.setStdErr(ferr);
		}
		return console;
	}

	private Exception closeRedirects(Exception error) {
		for(Closeable c : opened) {
			try {
				c.close();
			} catch (IOException e) {
				if( error == null ) {
					error = e;
				}
			}
		}
		opened.clear();
		return error;
	}
}
