package com.onec.log.cli.commands;

import com.onec.log.cli.config.PropertiesVersionProvider;
import org.springframework.stereotype.Component;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;

import java.util.concurrent.Callable;

@Component
@Command(name = "onec-log-cli",
         mixinStandardHelpOptions = true,
         versionProvider = PropertiesVersionProvider.class,
         description = "CLI tool for processing and exporting 1C Enterprise logs.",
         subcommands = {ExportCommand.class, StatusCommand.class})
public class LogCliCommand implements Callable<Integer> {

    @Spec
    CommandSpec spec;

    @Override
    public Integer call() {
        if (spec != null) {
            spec.commandLine().usage(spec.commandLine().getOut());
        }
        return 0;
    }
}
