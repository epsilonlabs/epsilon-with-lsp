package org.eclipse.epsilon.eol.staticanalyser.tests;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.Collection;

import org.eclipse.epsilon.eol.EolModule;
import org.eclipse.epsilon.eol.analyse.EolStaticAnalyser;
import org.eclipse.epsilon.etl.EtlModule;
import org.eclipse.epsilon.etl.analyse.EtlStaticAnalyser;
import org.junit.BeforeClass;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.runners.Parameterized.Parameters;

@RunWith(Parameterized.class)
public class EtlCompletionTests extends AbstractCompletionTest {

	private static final String RESOURCES = PROJECT_BASE_FOLDER + "resources/etlPrograms";
	private static final String PROGRAMSET = "completionPrograms";
	private static final String PROGRAMFILEEXTENSION = ".etl";
	private static final String MODEL_RESOURCES = PROJECT_BASE_FOLDER + "resources";
	private static final String MODELSET = "models";
	private static final String MODELFILEEXTENSION = ".ecore";
	private static final boolean ENABLECONSOLEOUTPUT = true;

	@BeforeClass
	public static void registerModelset() {
		registerModels(MODEL_RESOURCES, MODELSET, MODELFILEEXTENSION);
	}

	@Parameters(name = "{0}")
	public static Collection<Object[]> data() throws FileNotFoundException {
		return getEpsilonProgramCollection(RESOURCES, PROGRAMSET, PROGRAMFILEEXTENSION);
	}

	public EtlCompletionTests(String testTag, File epsilonTestFile) {
		super(testTag, epsilonTestFile, ENABLECONSOLEOUTPUT);
	}

	@Override
	protected EolModule createModule() {
		return new EtlModule();
	}

	@Override
	protected EolStaticAnalyser createStaticAnalyser() {
		return new EtlStaticAnalyser(createModelFactory());
	}
}
