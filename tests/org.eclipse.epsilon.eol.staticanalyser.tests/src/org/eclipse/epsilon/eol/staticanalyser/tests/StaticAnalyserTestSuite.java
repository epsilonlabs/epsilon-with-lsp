package org.eclipse.epsilon.eol.staticanalyser.tests;

import org.junit.runner.RunWith;
import org.junit.runners.Suite;
import org.junit.runners.Suite.SuiteClasses;

@RunWith(Suite.class)
@SuiteClasses({
	EolBuildTests.class,
	EolCompletionTests.class,
	ExpectedArgumentTypeRankingTests.class,
	CompletionExpectationParserTests.class,
	EvlBuildTests.class,
	EgxBuildTests.class,
	EtlBuildTests.class,
	EtlCompletionTests.class,
})
public class StaticAnalyserTestSuite {

}
