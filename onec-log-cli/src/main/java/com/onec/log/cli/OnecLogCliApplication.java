package com.onec.log.cli;

import com.onec.log.cli.commands.LogCliCommand;
import com.onec.log.core.util.UncaughtExceptionLogging;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import picocli.CommandLine;
import picocli.CommandLine.IFactory;

@SpringBootApplication
public class OnecLogCliApplication implements CommandLineRunner, ExitCodeGenerator {

	private final IFactory factory;
	private final LogCliCommand logCliCommand;
	private int exitCode;

	public OnecLogCliApplication(IFactory factory, LogCliCommand logCliCommand) {
		this.factory = factory;
		this.logCliCommand = logCliCommand;
	}

	public static void main(String[] args) {
		UncaughtExceptionLogging.installDefaultHandler();
		System.exit(SpringApplication.exit(SpringApplication.run(OnecLogCliApplication.class, args)));
	}

	@Override
	public void run(String... args) {
		exitCode = new CommandLine(logCliCommand, factory).execute(args);
	}

	@Override
	public int getExitCode() {
		return exitCode;
	}
}