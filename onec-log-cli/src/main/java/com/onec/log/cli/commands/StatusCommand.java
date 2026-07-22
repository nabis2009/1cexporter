package com.onec.log.cli.commands;

import org.springframework.stereotype.Component;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;

import java.io.PrintWriter;
import java.util.concurrent.Callable;

@Component
@Command(name = "status", description = "Shows the application status", mixinStandardHelpOptions = true)
public class StatusCommand implements Callable<Integer> {

    @Spec
    CommandSpec spec;

    @Override
    public Integer call() {
        PrintWriter out = spec.commandLine().getOut();
        out.println("Application Status: OPERATIONAL");
        out.println("Version: " + resolveVersion());
        out.flush();
        return 0;
    }

    private String resolveVersion() {
        if (spec != null && spec.parent() != null) {
            String[] versions = spec.parent().version();
            if (versions.length > 0) {
                return versions[0];
            }
        }
        return "DEV";
    }
}
