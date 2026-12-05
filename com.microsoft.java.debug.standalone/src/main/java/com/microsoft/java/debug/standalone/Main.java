/*******************************************************************************
* Copyright (c) 2026 Kevin Gatera and others.
* All rights reserved. This program and the accompanying materials
* are made available under the terms of the Eclipse Public License v1.0
* which accompanies this distribution, and is available at
* http://www.eclipse.org/legal/epl-v10.html
*
* Contributors:
*     Kevin Gatera - standalone launcher for the debugger core
*******************************************************************************/

package com.microsoft.java.debug.standalone;

import java.io.File;
import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

import com.microsoft.java.debug.core.Configuration;
import com.microsoft.java.debug.core.IEvaluatableBreakpoint;
import com.microsoft.java.debug.core.JavaBreakpointLocation;
import com.microsoft.java.debug.core.adapter.HotCodeReplaceEvent;
import com.microsoft.java.debug.core.adapter.ICompletionsProvider;
import com.microsoft.java.debug.core.adapter.IDebugAdapterContext;
import com.microsoft.java.debug.core.adapter.IEvaluationProvider;
import com.microsoft.java.debug.core.adapter.IHotCodeReplaceProvider;
import com.microsoft.java.debug.core.adapter.ISourceLookUpProvider;
import com.microsoft.java.debug.core.adapter.IVirtualMachineManagerProvider;
import com.microsoft.java.debug.core.adapter.ProtocolServer;
import com.microsoft.java.debug.core.adapter.ProviderContext;
import com.microsoft.java.debug.core.protocol.Messages;
import com.microsoft.java.debug.core.protocol.Types.CompletionItem;
import com.microsoft.java.debug.core.protocol.Types.SourceBreakpoint;
import com.sun.jdi.Bootstrap;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.StackFrame;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.Value;
import com.sun.jdi.VirtualMachineManager;

import io.reactivex.Observable;

/**
 * The debugger core over stdio, with no language server. It serves a client
 * that attaches to a JVM started with a JDWP agent, sets breakpoints by
 * method (Class#method) or by source line, steps, and reads stacks and
 * variables. Expression evaluation, completions and hot code replace need a
 * Java compiler and are not offered.
 */
public final class Main {
    private Main() {
    }

    /**
     * Serve one debug session on stdin and stdout, then exit.
     */
    public static void main(String[] args) {
        Logger.getLogger(Configuration.LOGGER_NAME).setLevel(Level.WARNING);
        ProviderContext providers = new ProviderContext();
        providers.registerProvider(IVirtualMachineManagerProvider.class, new VirtualMachines());
        providers.registerProvider(ISourceLookUpProvider.class, new SourceFiles());
        providers.registerProvider(IEvaluationProvider.class, new NoEvaluation());
        providers.registerProvider(IHotCodeReplaceProvider.class, new NoHotCodeReplace());
        providers.registerProvider(ICompletionsProvider.class, new NoCompletions());
        new ProtocolServer(System.in, System.out, providers) {
            // The session ends with its disconnect: the debuggee is already
            // released or ended when the answer is sent.
            @Override
            public void sendResponse(Messages.Response response) {
                super.sendResponse(response);
                if ("disconnect".equals(response.command)) {
                    System.exit(0);
                }
            }
        }.run();
        System.exit(0);
    }

    private static final class VirtualMachines implements IVirtualMachineManagerProvider {
        @Override
        public VirtualMachineManager getVirtualMachineManager() {
            return Bootstrap.virtualMachineManager();
        }
    }

    /** A class's source is its JDWP source path under one of the session's sourcePaths. */
    private static final class SourceFiles implements ISourceLookUpProvider {
        private String[] roots = new String[0];

        @Override
        public void initialize(IDebugAdapterContext context, Map<String, Object> options) {
            if (context.getSourcePaths() != null) {
                roots = context.getSourcePaths();
            }
        }

        @Override
        public boolean supportsRealtimeBreakpointVerification() {
            return false;
        }

        @Override
        public String[] getFullyQualifiedName(String uri, int[] lines, int[] columns) {
            String[] names = new String[lines.length];
            Arrays.fill(names, classOf(uri));
            return names;
        }

        /**
         * A line's class is the one its file is named for, under the source path
         * it lies in. The core also watches that class's nested, local and
         * anonymous classes (Class$*), so a line inside one of them still
         * stops. A second top-level class in the same file is not found.
         */
        @Override
        public JavaBreakpointLocation[] getBreakpointLocations(String uri, SourceBreakpoint[] breakpoints) {
            String className = classOf(uri);
            JavaBreakpointLocation[] locations = new JavaBreakpointLocation[breakpoints.length];
            for (int i = 0; i < breakpoints.length; i++) {
                locations[i] = new JavaBreakpointLocation(breakpoints[i].line, breakpoints[i].column);
                locations[i].setClassName(className);
            }
            return locations;
        }

        private String classOf(String uri) {
            if (uri == null || !uri.endsWith(".java")) {
                return null;
            }
            Path file = Paths.get(uri.startsWith("file:") ? URI.create(uri).getPath() : uri).normalize();
            Path best = null;
            for (String root : roots) {
                Path base = Paths.get(root).normalize();
                if (file.startsWith(base) && (best == null || base.getNameCount() > best.getNameCount())) {
                    best = base;
                }
            }
            if (best == null) {
                return null;
            }
            String relative = best.relativize(file).toString();
            return relative.substring(0, relative.length() - ".java".length()).replace(File.separatorChar, '.');
        }

        @Override
        public String getSourceFileURI(String fullyQualifiedName, String sourcePath) {
            for (String root : roots) {
                File file = new File(root, sourcePath);
                if (file.isFile()) {
                    return file.getPath();
                }
            }
            return null;
        }

        @Override
        public String getSourceContents(String uri) {
            return "";
        }

        @Override
        public List<MethodInvocation> findMethodInvocations(String uri, int line) {
            return Collections.emptyList();
        }
    }

    private static final class NoEvaluation implements IEvaluationProvider {
        private static CompletableFuture<Value> unsupported() {
            return CompletableFuture.failedFuture(new UnsupportedOperationException("Evaluation is not offered."));
        }

        @Override
        public boolean isInEvaluation(ThreadReference thread) {
            return false;
        }

        @Override
        public CompletableFuture<Value> evaluate(String expression, ThreadReference thread, int depth) {
            return unsupported();
        }

        @Override
        public CompletableFuture<Value> evaluate(String expression, ObjectReference thisContext, ThreadReference thread) {
            return unsupported();
        }

        @Override
        public CompletableFuture<Value> evaluateForBreakpoint(IEvaluatableBreakpoint breakpoint, ThreadReference thread) {
            return unsupported();
        }

        @Override
        public CompletableFuture<Value> invokeMethod(ObjectReference thisContext, String methodName, String methodSignature,
                Value[] args, ThreadReference thread, boolean invokeSuper) {
            return unsupported();
        }

        @Override
        public void clearState(ThreadReference thread) {
        }
    }

    private static final class NoHotCodeReplace implements IHotCodeReplaceProvider {
        @Override
        public void onClassRedefined(Consumer<List<String>> consumer) {
        }

        @Override
        public CompletableFuture<List<String>> redefineClasses() {
            return CompletableFuture.completedFuture(Collections.emptyList());
        }

        @Override
        public Observable<HotCodeReplaceEvent> getEventHub() {
            return Observable.empty();
        }
    }

    private static final class NoCompletions implements ICompletionsProvider {
        @Override
        public List<CompletionItem> codeComplete(StackFrame frame, String snippet, int line, int column) {
            return Collections.emptyList();
        }
    }
}
